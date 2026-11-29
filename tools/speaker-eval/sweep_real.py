"""Runs the speaker pipeline on a real phone recording at several thresholds and prints a timeline."""
import os, sys
import numpy as np
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import diarize

path = sys.argv[1]
x = diarize.load(path, diarize.APP_RATE)[-int(85 * diarize.APP_RATE):]  # the played conversation
x16 = diarize.resample(x, diarize.APP_RATE, diarize.RATE)
model = os.path.join(diarize.DL, "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx")
os.environ.setdefault("VADTH", "0.4")
for th in [float(t) for t in sys.argv[2:]]:
    labels, n = diarize.run(x16, model, th)
    line = ["_"] * (len(x16) // 8000 + 1)
    for a, b, c in labels:
        for k in range(a // 8000, b // 8000 + 1):
            line[k] = "?" if c < 0 else "ABCDEFGHIJKL"[c % 12]
    print(f"{th:.2f} {n:2d} voices  " + "".join(line))
