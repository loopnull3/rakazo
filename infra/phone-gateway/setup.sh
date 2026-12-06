#!/usr/bin/env bash
# Installs the phone gateway's Python packages and its offline speech models (about 400 MB) next to
# this script. Run it again after an update; finished downloads are kept.
set -euo pipefail
cd "$(dirname "$0")"
python3 -m venv .venv
.venv/bin/pip install -q -r requirements.txt
mkdir -p models
cd models
release=https://github.com/k2-fsa/sherpa-onnx/releases/download
fetch() {
  [ -d "$2" ] || curl -fSL "$release/$1/$2.tar.bz2" | tar xj
}
fetch asr-models sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17
fetch tts-models sherpa-onnx-supertonic-3-tts-int8-2026-05-11
[ -f silero_vad.onnx ] || curl -fSLo silero_vad.onnx "$release/asr-models/silero_vad.onnx"
echo "Installed. Pair the phone, fill /etc/rakazo/phone-gateway.env and start the service."
