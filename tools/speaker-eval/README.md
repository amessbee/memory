# Speaker colour evaluation

The Python prototype used to pick the models and tune the speaker threshold. It runs the same steps as
`ml/SpeakerTagger.kt`: resample to 16 kHz, Silero VAD, a voiceprint for each 1.5 s, and online grouping.

Setup (files go in `ml/eval/`, which is git-ignored):

```sh
python3.12 -m venv ml/venv && ml/venv/bin/pip install sherpa-onnx numpy soundfile
mkdir -p ml/eval/tts && cd ml/eval
R=https://github.com/k2-fsa/sherpa-onnx/releases/download
curl -LO $R/asr-models/silero_vad_v5.onnx
curl -LO $R/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx
for f in fangjun-sr-1 fangjun-sr-2 fangjun-test-sr-1 leijun-sr-1 leijun-test-sr-1 leijun-test-sr-2 liudehua-sr-1 liudehua-test-sr-1 liudehua-test-sr-2; do curl -LO $R/speaker-recongition-models/$f.wav; done
# Synthetic voices (macOS): <Voice>_<n>.aiff, several lines each.
for v in Junior Karen Rishi Daniel "Flo (English (US))"; do t=${v%% *}; for i in 1 2 3 4; do say -v "$v" -o tts/${t}_$i.aiff "Line number $i, something a family might say at home."; done; done
```

Run (from this folder):

```sh
../../ml/venv/bin/python diarize.py ../../ml/eval/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx 0.40 0.45 0.50
MUSIC=0.1 VOICE=0.6 VADTH=0.4 ../../ml/venv/bin/python diarize.py <model> 0.45   # noisier room
../../ml/venv/bin/python sweep_real.py recording.aac 0.40 0.45 0.50               # a real phone recording
```

`diarize.py` reports speech found, music or silence marked as speech, number of colours, and purity
(one colour = one person) and coverage (one person = one colour). To make the on-device test's
fixture, write the conversation as 16-bit 44.1 kHz PCM to `ml/test-assets/conversation.pcm`, with
one int32 speaker id (or -1) per 1024-sample frame in `conversation.truth`.
