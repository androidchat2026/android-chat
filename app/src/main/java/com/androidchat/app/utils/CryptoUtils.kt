package com.androidchat.app.utils

import android.util.Base64
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object CryptoUtils {

    private const val ALGORITHM = "AES/GCM/NoPadding"
    private const val KEY_ALGORITHM = "AES"
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_LENGTH = 128

    /**
     * Derive a 256-bit AES key from two user UIDs (sorted so both users get the same key).
     */
    fun dmKey(uid1: String, uid2: String): SecretKeySpec {
        val combined = listOf(uid1, uid2).sorted().joinToString("|")
        return deriveKey(combined)
    }

    /**
     * Derive a 256-bit AES key from a group ID.
     */
    fun groupKey(groupId: String): SecretKeySpec = deriveKey(groupId)

    private fun deriveKey(input: String): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest, KEY_ALGORITHM)
    }

    /**
     * SHA-256 hex of a lowercased, trimmed email — stored instead of the raw address so
     * users stay findable by an exact email lookup without every signed-in user being
     * able to read (and harvest) everyone's actual email address.
     */
    fun emailHash(email: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(email.trim().lowercase().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * Encrypt plaintext. Returns Base64(IV + ciphertext).
     * Throws if encryption fails — a message must never silently fall back to
     * being sent as plaintext.
     */
    fun encrypt(plaintext: String, key: SecretKeySpec): String =
        encryptBytes(plaintext.toByteArray(Charsets.UTF_8), key)

    /**
     * Encrypt raw bytes in a single pass. Returns Base64(IV + ciphertext).
     * Use this for binary payloads (voice notes, images) — encrypting the raw
     * bytes once avoids the double-base64 inflation (1.78x) that pushed large
     * payloads over Firestore's 1 MB document limit.
     */
    fun encryptBytes(data: ByteArray, key: SecretKeySpec): String {
        val iv = ByteArray(GCM_IV_LENGTH).also {
            java.security.SecureRandom().nextBytes(it)
        }
        val cipher = Cipher.getInstance(ALGORITHM).apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH, iv))
        }
        val ciphertext = cipher.doFinal(data)
        return Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    }

    /**
     * Decrypt Base64(IV + ciphertext) to raw bytes. Throws on failure —
     * callers decide how to handle legacy formats.
     */
    fun decryptBytes(encoded: String, key: SecretKeySpec): ByteArray {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        val iv = combined.sliceArray(0 until GCM_IV_LENGTH)
        val data = combined.sliceArray(GCM_IV_LENGTH until combined.size)
        val cipher = Cipher.getInstance(ALGORITHM).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH, iv))
        }
        return cipher.doFinal(data)
    }

    /**
     * Decrypt Base64(IV + ciphertext). Returns the original string if decryption fails
     * (handles legacy unencrypted messages gracefully).
     */
    fun decrypt(ciphertext: String, key: SecretKeySpec): String {
        return try {
            val combined = Base64.decode(ciphertext, Base64.NO_WRAP)
            val iv = combined.sliceArray(0 until GCM_IV_LENGTH)
            val data = combined.sliceArray(GCM_IV_LENGTH until combined.size)
            val cipher = Cipher.getInstance(ALGORITHM).apply {
                init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_LENGTH, iv))
            }
            String(cipher.doFinal(data), Charsets.UTF_8)
        } catch (_: Exception) {
            ciphertext // return as-is for unencrypted legacy messages
        }
    }
}
