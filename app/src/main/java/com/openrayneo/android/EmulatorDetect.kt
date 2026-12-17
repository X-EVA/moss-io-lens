// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.openrayneo.android

import android.os.Build

/**
 * Emulator guard.
 *
 * sherpa-onnx (Silero VAD, SenseVoice, CAM++ embedding, pyannote segmentation) ships only
 * arm64-v8a / armeabi-v7a natives. On an x86_64 AVD the JNI loads but the first model
 * construction SEGVs (`signal 11 SEGV_MAPERR`, thread `conversation-pr`), which kills the
 * whole process before the UI can be exercised. PC-side testing therefore needs the speech
 * stack switched off, while every other subsystem (agent loop, HTTP, display arbiter, tools)
 * keeps working.
 *
 * This flag only disables on-device speech; it never changes behaviour on a real phone.
 */
internal object EmulatorDetect {
    val isEmulator: Boolean by lazy {
        val fp = Build.FINGERPRINT.lowercase()
        val model = Build.MODEL.lowercase()
        val product = Build.PRODUCT.lowercase()
        val hardware = Build.HARDWARE.lowercase()
        fp.startsWith("generic") || fp.contains("emulator") || fp.contains("vbox") ||
            model.contains("google_sdk") || model.contains("emulator") ||
            model.contains("android sdk built for") ||
            product.contains("sdk") || product.contains("emulator") ||
            hardware.contains("goldfish") || hardware.contains("ranchu") ||
            runCatching { System.getProperty("ro.kernel.qemu") == "1" }.getOrDefault(false)
    }
}