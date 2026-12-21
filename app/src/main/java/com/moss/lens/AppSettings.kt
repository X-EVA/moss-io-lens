// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
package com.moss.lens

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONException
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts API keys and endpoint configuration in Android Keystore. Secrets are never logged. */
internal class AppSettings(context: Context) {
    private val preferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val alias = "openrayneo.settings"

    /** What the last [read] found. */
    private enum class ReadState { OK, ABSENT, RESET, UNREADABLE }

    @Volatile private var lastRead = ReadState.OK

    /**
     * Why the last [read] could not return the stored settings, or null when it did.
     *
     * [RESET][ReadState.RESET] means the ciphertext was already unreadable and has been thrown
     * away, so the keys in it are gone for good; [UNREADABLE][ReadState.UNREADABLE] means the
     * ciphertext is still there and a later read may well succeed.
     */
    val readProblem: String? get() = when (lastRead) {
        ReadState.RESET -> "加密设置已损坏并被重置，之前保存的 API Key 与配置需要重新填写"
        ReadState.UNREADABLE -> "加密设置暂时读不出来（密文仍在），已拒绝覆盖保存"
        else -> null
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
        }.generateKey()
    }

    private fun deleteKeyAlias() {
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                if (containsAlias(alias)) deleteEntry(alias)
            }
        }
    }

    private fun resetCorruptedSettings(reason: String, error: Throwable) {
        Log.w("Moss", "$reason：${error.javaClass.simpleName}")
        preferences.edit().remove("data").apply()
        deleteKeyAlias()
    }

    private fun encrypt(payload: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return cipher.iv + cipher.doFinal(payload)
    }

    fun read(): JSONObject {
        val encrypted = preferences.getString("data", null)
        if (encrypted == null) {
            lastRead = ReadState.ABSENT
            return JSONObject()
        }
        return try {
            val bytes = Base64.decode(encrypted, Base64.NO_WRAP)
            require(bytes.size > 12) { "加密设置长度无效" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            val parsed = JSONObject(String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8))
            lastRead = ReadState.OK
            parsed
        } catch (error: KeyPermanentlyInvalidatedException) {
            resetCorruptedSettings("加密密钥已永久失效，已重置本机密钥与设置", error)
            lastRead = ReadState.RESET
            JSONObject()
        } catch (error: AEADBadTagException) {
            resetCorruptedSettings("加密设置密文校验失败，已重置本机设置", error)
            lastRead = ReadState.RESET
            JSONObject()
        } catch (error: IllegalArgumentException) {
            resetCorruptedSettings("加密设置格式损坏，已重置本机设置", error)
            lastRead = ReadState.RESET
            JSONObject()
        } catch (error: JSONException) {
            resetCorruptedSettings("解密后的设置 JSON 损坏，已重置本机设置", error)
            lastRead = ReadState.RESET
            JSONObject()
        } catch (error: Exception) {
            // The ciphertext is still there: a transient Keystore/provider error must not be
            // mistaken for "no settings". Callers that read-modify-save would otherwise write
            // back whatever they managed to read — one field — and erase the API keys.
            Log.w("Moss", "暂时无法读取加密设置，密文已保留：${error.javaClass.simpleName}")
            lastRead = ReadState.UNREADABLE
            JSONObject()
        }
    }

    fun save(settings: JSONObject) {
        // Overwriting while the stored settings could not be read would replace the user's keys
        // with whatever the caller managed to load — usually a single field.
        check(lastRead != ReadState.UNREADABLE) {
            "加密设置暂时读不出来（密文仍在），为免覆盖已保存的 API Key，本次保存被拒绝"
        }
        val payload = settings.toString().toByteArray(Charsets.UTF_8)
        val bytes = try {
            encrypt(payload)
        } catch (error: KeyPermanentlyInvalidatedException) {
            Log.w("Moss", "加密密钥已永久失效，重建密钥后重试保存：${error.javaClass.simpleName}")
            deleteKeyAlias()
            encrypt(payload)
        }
        check(preferences.edit().putString("data", Base64.encodeToString(bytes, Base64.NO_WRAP)).commit())
        lastRead = ReadState.OK
    }
}
