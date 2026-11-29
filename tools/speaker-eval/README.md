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

## Tuning the app (`score_fixtures.py`)

`score_fixtures.py` runs exactly the app's steps (`ml/SpeakerTagger.kt`, with the models bundled in
`ml/assets/ml`) on both device-test fixtures and prints the same scores as `SpeakerTaggerDeviceTest`;
the numbers agree with the app on the emulator to the percent. `--pieces` scores the old approach
(each 1.5 s voiceprint matched on its own) for comparison.

```sh
../../ml/venv/bin/python score_fixtures.py 0.45 0.50 0.55
```

| Threshold | Conversation (8 voices): purity / coverage / colours | Room (3 voices) |
|---|---|---|
| 0.45 | 100% / 95% / 11 | 72% / 100% / 2 (child-like voice merged with a man) |
| **0.50 (default)** | **100% / 95% / 12** | **100% / 100% / 3** |
| 0.55 | 100% / 94% / 13 | 100% / 98% / 4 |
| 0.50, `--pieces` (version 1.1) | 100% / 90% / 16 | 100% / 96% / 4 |

`realroom.pcm` is three synthetic voices taking turns through a laptop speaker, recorded by the phone
across a room. `room_truth.py` labels it offline with whole-turn voiceprints and hindsight
clustering, which recovers the script exactly, and writes `realroom.truth`.

Why runs: a 1.5 s voiceprint is noisy. Through a room, the child-like voice's first voiceprint scored
0.44–0.46 against the man's, right at the old threshold, and the online clusterer can't undo an early
merge. Averaged over a whole turn, the same voices score 0.70–0.87 against themselves and 0.21–0.39
against each other. Splitting runs at a voice change (a voiceprint scoring under 0.40 against the
run so far) keeps two people who talk without a pause apart.
