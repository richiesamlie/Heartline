// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts and decrypts trusted contact settings with an Android Keystore AES-GCM key. */
internal object Vault {
    private const val ALIAS = "heartline.contacts.v1"

    private val json = Json { ignoreUnknownKeys = true }

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    fun erase() = store().deleteEntry(ALIAS)

    private fun key(create: Boolean): SecretKey {
        (store().getKey(ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .build()
        return KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    fun seal(p: Protection): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        return cipher.iv + cipher.doFinal(json.encodeToString(p).encodeToByteArray())
    }

    fun open(payload: ByteArray?): Protection {
        if (payload == null || payload.size <= 12) return Protection()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, payload, 0, 12))
        return json.decodeFromString(cipher.doFinal(payload, 12, payload.size - 12).decodeToString())
    }
}
