package com.androidchat.app.utils

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CryptoUtilsTest {

    @Test
    fun `text encrypt-decrypt roundtrip returns original`() {
        val key = CryptoUtils.dmKey("uidA", "uidB")
        val plaintext = "Hello السلام عليكم 👋 — mixed unicode"
        val ciphertext = CryptoUtils.encrypt(plaintext, key)
        assertNotEquals(plaintext, ciphertext)
        assertEquals(plaintext, CryptoUtils.decrypt(ciphertext, key))
    }

    @Test
    fun `dm key is identical regardless of uid order`() {
        val k1 = CryptoUtils.dmKey("alice", "bob")
        val k2 = CryptoUtils.dmKey("bob", "alice")
        assertArrayEquals(k1.encoded, k2.encoded)
    }

    @Test
    fun `binary encrypt-decrypt roundtrip returns original bytes`() {
        val key = CryptoUtils.groupKey("group-123")
        // JPEG-like header plus arbitrary binary — must survive untouched
        val payload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x7F, 0x42) +
            ByteArray(4096) { (it * 31).toByte() }
        val encoded = CryptoUtils.encryptBytes(payload, key)
        assertArrayEquals(payload, CryptoUtils.decryptBytes(encoded, key))
    }

    @Test
    fun `decrypt falls back to input for legacy plaintext messages`() {
        val key = CryptoUtils.dmKey("uidA", "uidB")
        val legacy = "an old message stored before encryption existed"
        assertEquals(legacy, CryptoUtils.decrypt(legacy, key))
    }

    @Test
    fun `decrypt with wrong key does not reveal plaintext`() {
        val rightKey = CryptoUtils.dmKey("alice", "bob")
        val wrongKey = CryptoUtils.dmKey("alice", "mallory")
        val ciphertext = CryptoUtils.encrypt("secret", rightKey)
        // GCM auth fails → decrypt() falls back to returning the ciphertext as-is
        assertNotEquals("secret", CryptoUtils.decrypt(ciphertext, wrongKey))
    }

    @Test
    fun `emailHash normalises case and whitespace`() {
        val canonical = CryptoUtils.emailHash("test@example.com")
        assertEquals(canonical, CryptoUtils.emailHash("  Test@Example.COM  "))
        assertEquals(64, canonical.length)
        assertTrue(canonical.all { it in "0123456789abcdef" })
    }

    @Test
    fun `every encryption uses a fresh IV`() {
        val key = CryptoUtils.dmKey("uidA", "uidB")
        val c1 = CryptoUtils.encrypt("same message", key)
        val c2 = CryptoUtils.encrypt("same message", key)
        assertNotEquals("identical ciphertexts would leak message equality", c1, c2)
    }
}
