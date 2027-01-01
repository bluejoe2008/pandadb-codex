"""Local, length-prefixed worker. Never download models while serving a query."""
import hashlib
import os
from pathlib import Path
import struct
import sys

models = Path(os.environ["HOME"]) / ".hyperlpr3" / "20230229" / "onnx"
digest = hashlib.sha256()
for name in ("y5fu_640x_sim.onnx", "rpv3_mdict_160_r3.onnx", "litemodel_cls_96x_r1.onnx"):
    digest.update(hashlib.sha256((models / name).read_bytes()).digest())

import cv2
import hyperlpr3
import numpy as np
import onnxruntime

for lib in (hyperlpr3, cv2, np, onnxruntime):
    digest.update(lib.__version__.encode())
reader = hyperlpr3.LicensePlateCatcher(detect_level=hyperlpr3.DETECT_LEVEL_HIGH)
output = sys.stdout.buffer
output.write(digest.digest())
output.flush()
while header := sys.stdin.buffer.read(4):
    size, = struct.unpack(">I", header)
    data = sys.stdin.buffer.read(size)
    if len(data) != size:
        break
    try:
        image = cv2.imdecode(np.frombuffer(data, dtype=np.uint8), cv2.IMREAD_COLOR)
        if image is None:
            raise ValueError("invalid image")
        plates = reader(image)
        response = bytearray(struct.pack(">i", len(plates)))
        for text, score, *_ in plates:
            encoded = text.strip().upper().encode("utf-8")
            response += struct.pack(">dH", score, len(encoded)) + encoded
        output.write(response)
    except Exception:
        output.write(struct.pack(">i", -1))
    output.flush()
