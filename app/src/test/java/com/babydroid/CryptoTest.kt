package com.babydroid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.GeneralSecurityException

class CryptoTest {
    private val salt = ByteArray(Crypto.SALT_BYTES) { it.toByte() }
    private val babyNonce = ByteArray(Crypto.NONCE_BYTES) { 1 }
    private val parentNonce = ByteArray(Crypto.NONCE_BYTES) { 2 }
    private val master = Crypto.masterKey("correct horse", salt)

    private fun key(direction: String = Crypto.TO_PARENT, master: ByteArray = this.master) =
        Crypto.sessionKey(master, babyNonce, parentNonce, direction)

    @Test
    fun `sealed messages open with the same key in the same order`() {
        val sealer = Sealer(key())
        val opener = Opener(key())
        val first = sealer.seal(Protocol.TYPE_AUDIO, "one".toByteArray())
        val second = sealer.seal(Protocol.TYPE_VIDEO, "two".toByteArray())
        assertArrayEquals("one".toByteArray(), opener.open(Protocol.TYPE_AUDIO, first))
        assertArrayEquals("two".toByteArray(), opener.open(Protocol.TYPE_VIDEO, second))
    }

    @Test
    fun `ciphertext does not contain the plaintext and differs each time`() {
        val sealer = Sealer(key())
        val plain = "the same baby noises".toByteArray()
        val a = sealer.seal(Protocol.TYPE_AUDIO, plain)
        val b = sealer.seal(Protocol.TYPE_AUDIO, plain)
        assertFalse(a.contentEquals(b))
        assertFalse(String(a, Charsets.ISO_8859_1).contains("baby"))
    }

    @Test
    fun `a different password cannot open the message`() {
        val sealed = Sealer(key()).seal(Protocol.TYPE_AUDIO, "secret".toByteArray())
        val wrong = Opener(key(master = Crypto.masterKey("correct horsf", salt)))
        assertThrows(GeneralSecurityException::class.java) { wrong.open(Protocol.TYPE_AUDIO, sealed) }
    }

    @Test
    fun `a tampered message is rejected`() {
        val sealed = Sealer(key()).seal(Protocol.TYPE_AUDIO, "secret".toByteArray())
        for (index in sealed.indices) {
            val tampered = sealed.copyOf().also { it[index] = (it[index].toInt() xor 1).toByte() }
            assertThrows(GeneralSecurityException::class.java) { Opener(key()).open(Protocol.TYPE_AUDIO, tampered) }
        }
        assertThrows(GeneralSecurityException::class.java) {
            Opener(key()).open(Protocol.TYPE_AUDIO, sealed.copyOf(sealed.size - 1))
        }
    }

    @Test
    fun `the message type cannot be changed`() {
        val sealed = Sealer(key()).seal(Protocol.TYPE_VIDEO_STATE, byteArrayOf(1))
        assertThrows(GeneralSecurityException::class.java) { Opener(key()).open(Protocol.TYPE_SET_VIDEO, sealed) }
    }

    @Test
    fun `replayed reordered or dropped messages are rejected`() {
        val sealer = Sealer(key())
        val first = sealer.seal(Protocol.TYPE_AUDIO, "one".toByteArray())
        val second = sealer.seal(Protocol.TYPE_AUDIO, "two".toByteArray())

        val replay = Opener(key())
        replay.open(Protocol.TYPE_AUDIO, first)
        assertThrows(GeneralSecurityException::class.java) { replay.open(Protocol.TYPE_AUDIO, first) }
        // a rejected message does not desynchronise the stream
        assertArrayEquals("two".toByteArray(), replay.open(Protocol.TYPE_AUDIO, second))

        assertThrows(GeneralSecurityException::class.java) { Opener(key()).open(Protocol.TYPE_AUDIO, second) }
    }

    @Test
    fun `each direction and each connection has its own key`() {
        assertFalse(key(Crypto.TO_PARENT).encoded.contentEquals(key(Crypto.TO_BABY).encoded))
        val otherConnection = Crypto.sessionKey(master, ByteArray(Crypto.NONCE_BYTES) { 7 }, parentNonce, Crypto.TO_PARENT)
        assertFalse(key().encoded.contentEquals(otherConnection.encoded))
        val sealed = Sealer(key(Crypto.TO_PARENT)).seal(Protocol.TYPE_AUDIO, "x".toByteArray())
        assertThrows(GeneralSecurityException::class.java) {
            Opener(key(Crypto.TO_BABY)).open(Protocol.TYPE_AUDIO, sealed)
        }
    }

    @Test
    fun `master key depends on password and salt and is 256 bits`() {
        assertTrue(master.size == 32)
        assertArrayEquals(master, Crypto.masterKey("correct horse", salt))
        assertFalse(master.contentEquals(Crypto.masterKey("Correct horse", salt)))
        assertFalse(master.contentEquals(Crypto.masterKey("correct horse", ByteArray(Crypto.SALT_BYTES))))
    }

    @Test
    fun `random bytes are not repeated`() {
        assertFalse(Crypto.randomBytes(16).contentEquals(Crypto.randomBytes(16)))
    }
}
