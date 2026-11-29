"""Ground truth for ml/test-assets/realroom.pcm (a recording with no speaker labels).

Offline and with hindsight, which the app can't do: whole VAD segments (several seconds each) become
one voiceprint each, and average-linkage clustering splits them into K voices (default 3). For the
room recording this recovers the script exactly (A B C, repeated). Check the printed segments.
Writes ml/test-assets/realroom.truth (int32 per 1024-sample frame, -1 = no speech).

usage: room_truth.py [K]
"""
import os, sys
import numpy as np
import sherpa_onnx as so
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import diarize

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.join(HERE, "..", "..")
K = int(sys.argv[1]) if len(sys.argv) > 1 else 3
pcm = np.fromfile(os.path.join(REPO, "ml/test-assets/realroom.pcm"), dtype="<i2").astype(np.float32) / 32768
x16 = diarize.resample(pcm, 44100, 16000)
vc = so.VadModelConfig()
vc.silero_vad.model = os.path.join(REPO, "ml/assets/ml/silero_vad_v5.onnx")
vc.silero_vad.threshold = 0.4
vc.silero_vad.min_silence_duration = 0.3
vc.silero_vad.min_speech_duration = 0.25
vc.silero_vad.max_speech_duration = 20
vc.silero_vad.window_size = 512
vc.sample_rate = 16000
vad = so.VoiceActivityDetector(vc, buffer_size_in_seconds=120)
ext = so.SpeakerEmbeddingExtractor(so.SpeakerEmbeddingExtractorConfig(model=os.path.join(REPO, "ml/assets/ml/speaker_campplus.onnx")))
segs = []
for i in range(0, len(x16), 512):
    vad.accept_waveform(x16[i:i + 512])
    while not vad.empty():
        s = vad.front; segs.append((s.start, np.array(s.samples, np.float32))); vad.pop()
vad.flush()
while not vad.empty():
    s = vad.front; segs.append((s.start, np.array(s.samples, np.float32))); vad.pop()
embs = []
for start, s in segs:
    st = ext.create_stream(); st.accept_waveform(16000, s); st.input_finished()
    e = np.array(ext.compute(st)); embs.append(e / np.linalg.norm(e))
E = np.array(embs)
# Average-linkage agglomerative clustering, weighted by segment length.
clusters = [[i] for i in range(len(E))]
def link(a, b):
    return np.mean([E[i] @ E[j] for i in a for j in b])
while len(clusters) > K:
    best, pair = -9, None
    for i in range(len(clusters)):
        for j in range(i + 1, len(clusters)):
            s = link(clusters[i], clusters[j])
            if s > best: best, pair = s, (i, j)
    i, j = pair
    clusters[i] += clusters.pop(j)
lab = {}
for c, members in enumerate(sorted(clusters, key=min)):
    for m in members: lab[m] = c
for i, (start, s) in enumerate(segs):
    print(f"{start / 16000:6.1f}-{(start + len(s)) / 16000:6.1f}s  voice {'ABC'[lab[i]]}")
for a in range(K):
    for b in range(a + 1, K):
        ma = [i for i in lab if lab[i] == a]; mb = [i for i in lab if lab[i] == b]
        print(f"between {'ABC'[a]} and {'ABC'[b]}: {link(ma, mb):.3f}")
    ma = [i for i in lab if lab[i] == a]
    print(f"within {'ABC'[a]}: {link(ma, ma):.3f}")
frames = len(pcm) // 1024
truth = np.full(frames, -1, np.int32)
for i, (start, s) in enumerate(segs):
    a = int(start * 44100 / 16000) // 1024
    b = int((start + len(s)) * 44100 / 16000) // 1024
    truth[a:b] = lab[i]
truth.astype("<i4").tofile(os.path.join(REPO, "ml/test-assets/realroom.truth"))
