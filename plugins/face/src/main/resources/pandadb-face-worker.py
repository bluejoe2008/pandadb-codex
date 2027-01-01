"""Read images from PandaDB and return normalized SFace descriptors over pipes."""
import struct
import sys

import cv2
import numpy as np


def read_exact(source, count):
    data = source.read(count)
    if len(data) != count:
        raise EOFError("truncated image from PandaDB")
    return data


def recognize(data, detector, recognizer):
    image = cv2.imdecode(np.frombuffer(data, dtype=np.uint8), cv2.IMREAD_COLOR)
    if image is None:
        raise ValueError("image could not be decoded")
    height, width = image.shape[:2]
    if max(height, width) > 1600:
        scale = 1600 / max(height, width)
        image = cv2.resize(
            image, (max(1, round(width * scale)), max(1, round(height * scale))),
            interpolation=cv2.INTER_AREA,
        )
        height, width = image.shape[:2]
    detector.setInputSize((width, height))
    _, faces = detector.detect(image)
    if faces is None:
        return []
    descriptors = []
    for face in faces:
        aligned = recognizer.alignCrop(image, face)
        vector = recognizer.feature(aligned).reshape(-1)
        norm = np.linalg.norm(vector)
        if np.isfinite(norm) and norm > 0:
            descriptors.append((vector / norm).astype(">f4"))
    return descriptors


def main():
    cv2.setNumThreads(1)
    detector = cv2.FaceDetectorYN.create(sys.argv[1], "", (320, 320), 0.85, 0.3, 5000)
    recognizer = cv2.FaceRecognizerSF.create(sys.argv[2], "")
    source, output = sys.stdin.buffer, sys.stdout.buffer
    output.write(struct.pack(">I", 0x50444246))
    output.flush()
    while header := source.read(4):
        size, = struct.unpack(">I", header)
        data = read_exact(source, size)
        try:
            descriptors = recognize(data, detector, recognizer)
        except (ValueError, cv2.error):
            output.write(struct.pack(">i", -1))
        else:
            output.write(struct.pack(">i", len(descriptors)))
            for descriptor in descriptors:
                output.write(struct.pack(">I", descriptor.size))
                output.write(descriptor.tobytes())
        output.flush()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
