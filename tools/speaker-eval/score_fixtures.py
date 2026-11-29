"""Scores the speaker pipeline on the on-device test fixtures, exactly as SpeakerTaggerDeviceTest does.

usage: score_fixtures.py [--pieces] threshold ...

Uses ml/test-assets/{conversation,realroom}.{pcm,truth} and the models bundled with the app
(ml/assets/ml). Mirrors ml/SpeakerTagger.kt: 44.1 -> 16 kHz, Silero VAD fed 512 samples at a time
(5 s cap), 1.5 s voiceprints grouped into runs of one voice (CHANGE_SIMILARITY), one match per run,
then single-voiceprint flips smoothed. With --pieces, every 1.5 s voiceprint is matched on its own
(the app before version 1.2), for comparison. The app's results on the emulator match these numbers.
"""
import os
import sys

import numpy as np
import sherpa_onnx as so

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import diarize  # noqa: E402  (resampler, clusterer)

REPO = os.path.join(HERE, "..", "..")
MODELS = os.path.join(REPO, "ml", "assets", "ml")
FIXTURES = os.path.join(REPO, "ml", "test-assets")
RATE = 16000
PIECE = RATE * 3 // 2
MIN_PIECE = RATE // 2
CHANGE_SIMILARITY = 0.40

extractor = so.SpeakerEmbeddingExtractor(
    so.SpeakerEmbeddingExtractorConfig(model=os.path.join(MODELS, "speaker_campplus.onnx"), num_threads=1))


def vad_segments(x16):
    c = so.VadModelConfig()
    c.silero_vad.model = os.path.join(MODELS, "silero_vad_v5.onnx")
    c.silero_vad.threshold = 0.4
    c.silero_vad.min_silence_duration = 0.3
    c.silero_vad.min_speech_duration = 0.25
    c.silero_vad.max_speech_duration = 5
    c.silero_vad.window_size = 512
    c.sample_rate = RATE
    c.num_threads = 1
    vad = so.VoiceActivityDetector(c, buffer_size_in_seconds=60)
    out = []

    def drain():
        while not vad.empty():
            out.append((vad.front.start, np.array(vad.front.samples, np.float32)))
            vad.pop()

    for i in range(0, len(x16) - 511, 512):
        vad.accept_waveform(x16[i:i + 512])
        drain()
    vad.flush()
    drain()
    return out


def embed(samples):
    s = extractor.create_stream()
    s.accept_waveform(RATE, samples)
    s.input_finished()
    e = np.array(extractor.compute(s))
    return e / np.linalg.norm(e)


def label(segments, threshold, pieces_only):
    """Returns (start, end, speaker) per 1.5 s piece, speaker -2 where too short to tell."""
    clusterer = diarize.OnlineClusterer(threshold, max_weight=50)
    out = []
    for start, samples in segments:
        n = len(samples)
        count = max(1, round(n / PIECE))
        bounds = [k * n // count for k in range(count + 1)]
        prints = [embed(samples[a:b]) if b - a >= MIN_PIECE else None for a, b in zip(bounds, bounds[1:])]
        labels = [-2] * count
        if pieces_only:
            labels = [clusterer.assign(p) if p is not None else -2 for p in prints]
        else:
            runs, total = [], None
            for i, p in enumerate(prints):
                if p is None:
                    continue
                if total is not None and float(p @ total) / np.linalg.norm(total) >= CHANGE_SIMILARITY:
                    total = total + p
                    runs[-1][1].append(i)
                else:
                    total = p.copy()
                    runs.append([total, [i]])
                runs[-1][0] = total
            for total, members in runs:
                speaker = clusterer.assign(total)
                for i in members:
                    labels[i] = speaker
        for i in range(1, count - 1):
            if labels[i - 1] == labels[i + 1] and labels[i] != labels[i - 1] and labels[i - 1] >= 0:
                labels[i] = labels[i - 1]
        out += [(start + a, start + b, c) for a, b, c in zip(bounds, bounds[1:], labels)]
    return out


def score(labels, truth):
    pred = np.full(len(truth), -1)
    for a, b, c in labels:
        fa, fb = int(a * 44100 / RATE) // 1024, int(b * 44100 / RATE) // 1024
        pred[fa:fb] = c if c >= 0 else -3
    speech = truth >= 0
    mask = speech & (pred >= 0)
    t_ids, p_ids = sorted(set(truth[speech])), sorted(set(pred[mask]))
    m = np.array([[np.sum(mask & (truth == t) & (pred == p)) for p in p_ids] for t in t_ids])
    return (speech & (pred != -1)).sum() / speech.sum(), m.max(axis=0).sum() / m.sum(), m.max(axis=1).sum() / m.sum(), len(p_ids)


if __name__ == "__main__":
    args = sys.argv[1:]
    pieces_only = "--pieces" in args
    thresholds = [float(a) for a in args if a != "--pieces"] or [0.50]
    for name in ["conversation", "realroom"]:
        pcm_path = os.path.join(FIXTURES, name + ".pcm")
        if not os.path.exists(pcm_path):
            print(f"{name}: missing ({pcm_path})")
            continue
        pcm = np.fromfile(pcm_path, dtype="<i2").astype(np.float32) / 32768
        truth = np.fromfile(os.path.join(FIXTURES, name + ".truth"), dtype="<i4")
        segments = vad_segments(diarize.resample(pcm, 44100, RATE))
        for th in thresholds:
            found, purity, coverage, colours = score(label(segments, th, pieces_only), truth)
            print(f"{name:12s} {th:.2f}: speech found {found:.0%}, purity {purity:.0%}, coverage {coverage:.0%}, {colours} colours")
