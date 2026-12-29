"""Download and verify the OpenCV model files used by pandadb.yaml."""
import argparse
import hashlib
import shutil
import tempfile
from pathlib import Path
from urllib.request import urlopen

ROOT = Path(__file__).resolve().parents[1]
REVISION = "48b10fa505aeb51fbd127fc60a5c660040e823b7"
BASE = f"https://media.githubusercontent.com/media/opencv/opencv_zoo/{REVISION}/models"
MODELS = (
    (
        "face_detection_yunet",
        "face_detection_yunet_2023mar.onnx",
        "8f2383e4dd3cfbb4553ea8718107fc0423210dc964f9f4280604804ed2552fa4",
    ),
    (
        "face_recognition_sface",
        "face_recognition_sface_2021dec.onnx",
        "0ba9fbfa01b5270c96627c4ef784da859931e02f04419c829e83484087c34e79",
    ),
)


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def fetch(directory):
    directory.mkdir(parents=True, exist_ok=True)
    for model, name, expected in MODELS:
        target = directory / name
        if target.is_file() and digest(target) == expected:
            print(f"Verified {target}")
            continue
        with tempfile.TemporaryDirectory(dir=directory) as staging:
            partial = Path(staging) / name
            with urlopen(f"{BASE}/{model}/{name}", timeout=90) as response:
                with partial.open("wb") as output:
                    shutil.copyfileobj(response, output)
            if digest(partial) != expected:
                raise RuntimeError(f"Unexpected SHA-256 for {name}")
            partial.replace(target)
        print(f"Downloaded and verified {target}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--directory", type=Path, default=ROOT / "models")
    fetch(parser.parse_args().directory)
