#!/bin/sh
set -eu
home=${1:-models/plate}
dir="$home/.hyperlpr3/20230229/onnx"
mkdir -p "$dir"
python3 -m venv "$home/venv"
"$home/venv/bin/python" -m pip install numpy==1.26.4 opencv-python-headless==4.10.0.84 onnxruntime==1.32.0 tqdm requests loguru
"$home/venv/bin/python" -m pip install --no-deps hyperlpr3==0.1.3
cd "$dir"
fetch() {
  if printf '%s  %s\n' "$2" "$1" | sha256sum --check --status 2>/dev/null; then return; fi
  curl -fLsS --retry 2 --max-time 120 "https://raw.githubusercontent.com/szad670401/HyperLPR/58ad4ef736fec5289e8c8cb842e066e70c4672c3/resource/models/onnx/$1" -o "$1.part"
  printf '%s  %s\n' "$2" "$1.part" | sha256sum --check
  mv "$1.part" "$1"
}
fetch y5fu_640x_sim.onnx 0306de937471b87f56eb3f5620815e7e7058f8ab7428e0734fc64627cc4d716c
fetch rpv3_mdict_160_r3.onnx 35521a46fd8beaa6fd942f969bc666f4ef5c8433d2082eae002e6c94c5d307a2
fetch litemodel_cls_96x_r1.onnx fe123688d3bf08b9ef029fcd57f3ac4644ac2e5ef8b9e7a676aacd5fad152142
