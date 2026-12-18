package com.allfiction.app.core

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 키·토큰 암호화 (Android Keystore AES-256-GCM).
 *
 * 암호 키는 폰의 보안 하드웨어(Keystore)에 있고 앱 밖으로 꺼낼 수 없습니다.
 * 앱을 덮어서 업데이트해도 키가 유지되어 다시 입력할 필요가 없고,
 * 앱을 지우면 키도 같이 사라집니다.
 */
object SecureBox {
    private const val ALIAS = "allfiction_secrets_v1"
    private const val PREFIX = "enc1:"
    private const val TAG = "SecureBox"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(c.iv + ct, Base64.NO_WRAP)
    }

    /** 암호문이면 풀고, 예전 평문이면 그대로 돌려줍니다 (이전 버전에서 옮겨 올 때). 실패하면 null */
    fun decrypt(value: String?): String? {
        if (value == null) return null
        if (!value.startsWith(PREFIX)) return value
        return try {
            val all = Base64.decode(value.removePrefix(PREFIX), Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all, 0, 12))
            String(c.doFinal(all, 12, all.size - 12), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.w(TAG, "decrypt", e)
            null
        }
    }

    fun isEncrypted(value: String?) = value?.startsWith(PREFIX) == true
}
