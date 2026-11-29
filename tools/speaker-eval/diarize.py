"""Prototype of the on-device speaker colouring: VAD -> 1.5 s chunks -> embeddings -> online clustering.

Usage: python diarize.py <model.onnx> [threshold ...]
Builds a test conversation (synthetic + real voices over background music), runs the pipeline at
44.1 kHz input like the app, and reports VAD quality and speaker purity/coverage.

This is the first prototype, used to pick the models: it matches every 1.5 s voiceprint on its own.
The app now averages consecutive voiceprints of one voice before matching; score_fixtures.py runs
exactly the app's steps and is what the default threshold was tuned with.
"""
import glob
import os
import subprocess
import sys

import numpy as np
import sherpa_onnx as so
import soundfile as sf

HERE = os.path.dirname(os.path.abspath(__file__))
# Models and sample voices (see README.md here). Defaults to <repo>/ml/eval.
DL = os.environ.get("EVAL_DATA", os.path.join(HERE, "..", "..", "ml", "eval"))
APP_RATE = 44100
RATE = 16000
rng = np.random.default_rng(7)


def load(path, rate):
    """Decode any audio file to mono float32 at `rate` with ffmpeg."""
    out = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", path, "-ac", "1", "-ar", str(rate), "-f", "f32le", "-"],
        check=True, capture_output=True,
    ).stdout
    return np.frombuffer(out, dtype=np.float32).copy()


def music(n, rate):
    """A soft chord progression with some noise: stands in for background music."""
    t = np.arange(n) / rate
    chords = [(220, 277, 330), (196, 247, 294), (175, 220, 262), (196, 247, 294)]
    out = np.zeros(n, dtype=np.float32)
    seg = 2 * rate
    for i in range(0, n, seg):
        f = chords[(i // seg) % len(chords)]
        tt = t[i:i + seg]
        out[i:i + seg] = sum(np.sin(2 * np.pi * fr * tt) for fr in f) / 3
    level = float(os.environ.get("MUSIC", "0.05"))
    return level * out + level / 5 * rng.standard_normal(n).astype(np.float32)


def build_conversation():
    """Interleaves turns from 8 speakers with pauses and music-only stretches. Returns audio and truth."""
    turns = []
    for path in sorted(glob.glob(os.path.join(DL, "tts", "*.aiff"))):
        turns.append((os.path.basename(path).split("_")[0], path))
    for path in sorted(glob.glob(os.path.join(DL, "*-sr-*.wav"))):
        turns.append((os.path.basename(path).split("-")[0], path))
    order = rng.permutation(len(turns))
    pieces, truth = [], []
    for k, idx in enumerate(order):
        who, path = turns[idx]
        audio = load(path, APP_RATE)
        audio = audio / (np.abs(audio).max() + 1e-9) * rng.uniform(0.3, 0.8) * float(os.environ.get("VOICE", "1"))
        gap = int(rng.uniform(0.3, 1.2) * APP_RATE)
        if k % 6 == 5:
            gap = 4 * APP_RATE  # music only
        pieces += [np.zeros(gap, np.float32), audio]
        truth += [np.full(gap, -1), np.full(len(audio), hash(who) % 1000)]
    names = {hash(t[0]) % 1000: t[0] for t in turns}
    x = np.concatenate(pieces)
    y = np.concatenate(truth)
    x = x + music(len(x), APP_RATE)
    return x.astype(np.float32), y, names


def resample(x, src, dst):
    """Windowed-sinc resampler, the same maths the app uses (see Resampler.kt)."""
    ratio = src / dst
    cutoff = 0.45 * dst / src * 2  # normalised to src Nyquist
    half = 16
    n_out = int(len(x) / ratio)
    pos = np.arange(n_out) * ratio
    base = np.floor(pos).astype(int)
    frac = pos - base
    out = np.zeros(n_out, np.float32)
    for k in range(-half + 1, half + 1):
        idx = np.clip(base + k, 0, len(x) - 1)
        d = k - frac
        w = cutoff * np.sinc(cutoff * d) * (0.5 + 0.5 * np.cos(np.pi * d / half))
        out += x[idx] * w
    return out


class OnlineClusterer:
    def __init__(self, threshold, max_weight=30):
        self.threshold = threshold
        self.max_weight = max_weight
        self.centroids, self.weights = [], []

    def assign(self, e):
        e = e / (np.linalg.norm(e) + 1e-9)
        if self.centroids:
            sims = [float(c @ e) for c in self.centroids]
            best = int(np.argmax(sims))
            if sims[best] >= self.threshold:
                w = min(self.weights[best], self.max_weight)
                c = self.centroids[best] * w + e
                self.centroids[best] = c / np.linalg.norm(c)
                self.weights[best] += 1
                return best
        self.centroids.append(e)
        self.weights.append(1)
        return len(self.centroids) - 1


def run(x16, model, threshold, chunk_s=1.5, min_s=0.5):
    vc = so.VadModelConfig()
    vc.silero_vad.model = os.path.join(DL, "silero_vad_v5.onnx")
    vc.silero_vad.threshold = float(os.environ.get("VADTH", "0.5"))
    vc.silero_vad.min_silence_duration = 0.3
    vc.silero_vad.min_speech_duration = 0.25
    vc.silero_vad.max_speech_duration = 8
    vc.silero_vad.window_size = 512
    vc.sample_rate = RATE
    vc.num_threads = 1
    vad = so.VoiceActivityDetector(vc, buffer_size_in_seconds=60)
    ext = so.SpeakerEmbeddingExtractor(so.SpeakerEmbeddingExtractorConfig(model=model, num_threads=1))
    cl = OnlineClusterer(threshold)

    def embed(s):
        st = ext.create_stream()
        st.accept_waveform(RATE, s)
        st.input_finished()
        return np.array(ext.compute(st))

    labels = []  # (start, end, cluster) in 16 kHz samples
    def drain():
        while not vad.empty():
            seg = vad.front
            start, samples = seg.start, np.array(seg.samples, np.float32)
            vad.pop()
            n = len(samples)
            chunk = int(chunk_s * RATE)
            pieces = max(1, round(n / chunk))
            bounds = np.linspace(0, n, pieces + 1).astype(int)
            seg_labels = []
            for a, b in zip(bounds[:-1], bounds[1:]):
                if b - a < min_s * RATE:
                    seg_labels.append((start + a, start + b, -2))  # too short to tell
                    continue
                seg_labels.append((start + a, start + b, cl.assign(embed(samples[a:b]))))
            # Smooth single-chunk flips inside one utterance.
            for i in range(1, len(seg_labels) - 1):
                p, c, nx = seg_labels[i - 1][2], seg_labels[i][2], seg_labels[i + 1][2]
                if p == nx and c != p:
                    seg_labels[i] = (seg_labels[i][0], seg_labels[i][1], p)
            labels.extend(seg_labels)

    for i in range(0, len(x16), 512):
        vad.accept_waveform(x16[i:i + 512])
        drain()
    vad.flush()
    drain()
    return labels, len(cl.centroids)


def evaluate(labels, y16, names):
    pred = np.full(len(y16), -1)
    for a, b, c in labels:
        pred[a:b] = c if c >= 0 else -3
    speech = y16 >= 0
    detected = pred != -1
    vad_recall = (speech & detected).sum() / speech.sum()
    false_speech = (~speech & detected).sum() / (~speech).sum()
    mask = speech & (pred >= 0)
    true_ids = sorted(set(y16[speech]))
    pred_ids = sorted(set(pred[mask]))
    m = np.array([[np.sum(mask & (y16 == t) & (pred == p)) for p in pred_ids] for t in true_ids])
    purity = m.max(axis=0).sum() / m.sum()
    coverage = m.max(axis=1).sum() / m.sum()
    print(f"  VAD: speech found {vad_recall:.0%}, music/silence marked as speech {false_speech:.1%}")
    print(f"  clusters: {len(pred_ids)} for {len(true_ids)} speakers; purity {purity:.0%}, coverage {coverage:.0%}")
    for ti, t in enumerate(true_ids):
        row = m[ti]
        top = np.argsort(row)[::-1][:3]
        parts = ", ".join(f"c{pred_ids[j]}:{row[j] / row.sum():.0%}" for j in top if row[j] > 0)
        print(f"    {names[t]:10s} -> {parts}")


if __name__ == "__main__":
    model = sys.argv[1]
    thresholds = [float(t) for t in sys.argv[2:]] or [0.5]
    x, y, names = build_conversation()
    print(f"conversation: {len(x) / APP_RATE:.0f} s, {len(names)} speakers")
    x16 = resample(x, APP_RATE, RATE)
    y16 = y[(np.arange(len(x16)) * APP_RATE / RATE).astype(int)]
    for th in thresholds:
        print(f"{os.path.basename(model)} threshold {th}")
        labels, n = run(x16, model, th)
        evaluate(labels, y16, names)
