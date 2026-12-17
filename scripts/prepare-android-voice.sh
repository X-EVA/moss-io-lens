#!/bin/sh
# Copyright 2026 Tobi1chi
# SPDX-License-Identifier: Apache-2.0
#
# Only what the APK must contain to build and run: the sherpa-onnx runtime plus the two tiny
# models every recognition path depends on (VAD to cut sentences, GTCRN to denoise).
# The big ones — SenseVoice, CAM++, pyannote — are downloaded per model inside the app
# (设置 → 语音模型), so nobody has to ship 240 MB they may not want.
set -eu
repo_dir=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
app_dir="$repo_dir/app"
[ -d "$repo_dir/android/app" ] && app_dir="$repo_dir/android/app"
voice_assets="$app_dir/src/main/assets/voice-models"
voice_libs="$app_dir/libs"
mkdir -p "$voice_assets" "$voice_libs"
fetch() {
    if [ ! -s "$2" ]; then
        curl -fL --silent --show-error "$1" -o "$2.part"
        mv "$2.part" "$2"
    fi
}
if [ "${OPENRAYNEO_VOICE_MODELS_ONLY:-0}" != 1 ]; then
    fetch https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.1/sherpa-onnx-2.0.1.aar "$voice_libs/sherpa-onnx-2.0.1.aar"
fi
fetch https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx "$voice_assets/silero-vad.onnx"
fetch https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx "$voice_assets/gtcrn_simple.onnx"