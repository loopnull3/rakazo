#!/usr/bin/env bash
# Builds the cover screen's speech engine for the Snapdragon NPU: sherpa-onnx with Qualcomm QNN
# for arm64 Android, plus the QNN runtime for the chosen Hexagon versions. The next app build
# picks it up; delete npu-speech/build to go back to the phone's recognizer.
#
#   ANDROID_NDK=~/Android/Sdk/ndk/27.2.12479018 HTP_ARCHS=v73 ./build.sh
#
# HTP_ARCHS lists the Hexagon versions to support (v68 SM8350, v69 SM8450/SM8475, v73 SM8550,
# v75 SM8650, v79 SM8750, v81 SM8850); each adds about 10 MB to the app.
set -euo pipefail

SHERPA_ONNX_TAG=v2.0.3
QNN_VERSION=2.40.0.251030
QNN_RELEASE=https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models-qnn
HTP_ARCHS=${HTP_ARCHS:-v68 v69 v73 v75 v79 v81}
: "${ANDROID_NDK:?Set ANDROID_NDK to the Android NDK folder}"

out=$(cd "$(dirname "$0")" && pwd)/build
work=$out/work
mkdir -p "$work"
cd "$work"

if [ ! -d sherpa-onnx ]; then
  git clone --depth 1 --branch "$SHERPA_ONNX_TAG" https://github.com/k2-fsa/sherpa-onnx
fi
for part in include libs; do
  if [ ! -d "qnn-$part-$QNN_VERSION" ]; then
    curl -fSL "$QNN_RELEASE/qnn-$part-$QNN_VERSION.tar.bz2" | tar xj
  fi
done

(
  cd sherpa-onnx
  export ANDROID_NDK QNN_SDK_ROOT="$work/qnn-include-$QNN_VERSION"
  export SHERPA_ONNX_ENABLE_QNN=ON SHERPA_ONNX_ENABLE_TTS=OFF SHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=OFF
  ./build-android-arm64-v8a.sh
)

libs=$out/jniLibs/arm64-v8a
api=$out/java/com/k2fsa/sherpa/onnx
assets=$out/assets/rakazo-npu-speech
rm -rf "$out/jniLibs" "$out/java" "$out/assets"
mkdir -p "$libs" "$api" "$assets"
for name in OfflineRecognizer OfflineStream FeatureConfig HomophoneReplacerConfig QnnConfig Vad; do
  cp "sherpa-onnx/sherpa-onnx/kotlin-api/$name.kt" "$api/"
done
curl -fSL -o "$assets/silero_vad.onnx" https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx
qnn=qnn-libs-$QNN_VERSION
cp "$qnn/libQnnHtp.so" "$qnn/libQnnSystem.so" "$libs/"
for arch in $HTP_ARCHS; do
  cp "$qnn/libQnnHtpV${arch#v}Stub.so" "$qnn/libQnnHtpV${arch#v}Skel.so" "$libs/"
done
# Last, as the app build checks for it.
cp sherpa-onnx/build-android-arm64-v8a/install/lib/libonnxruntime.so \
  sherpa-onnx/build-android-arm64-v8a/install/lib/libsherpa-onnx-jni.so "$libs/"
du -sh "$libs"
