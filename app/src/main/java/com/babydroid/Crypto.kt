package com.babydroid

import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Password-based protection of the link.
 *
 * - master key  = PBKDF2-HMAC-SHA256(password, salt chosen by the baby phone)
 * - session key = HMAC-SHA256(master key, baby nonce | parent nonce | direction), one per direction
 * - every message after the hellos is sealed with AES-256-GCM; the nonce is a message counter,
 *   and the message type is authenticated as associated data.
 *
 * A phone that does not know the password can neither produce a valid message nor read one.
 */
object Crypto {
    const val MIN_PASSWORD_LENGTH = 6
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 16
    const val TO_PARENT = "baby->parent"
    const val TO_BABY = "parent->baby"
    val AUTH_TOKEN = "babydroid-auth".toByteArray()

    private const val PBKDF2_ITERATIONS = 120_000
    private val random = SecureRandom()

    fun randomBytes(count: Int) = ByteArray(count).also { random.nextBytes(it) }

    /** Deliberately slow (a few hundred ms): call it off the main thread. */
    fun masterKey(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    fun sessionKey(master: ByteArray, babyNonce: ByteArray, parentNonce: ByteArray, direction: String): SecretKey {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(master, "HmacSHA256"))
        mac.update(babyNonce)
        mac.update(parentNonce)
        return SecretKeySpec(mac.doFinal(direction.toByteArray()), "AES")
    }
}

/** Encrypts the messages of one direction of one connection. Messages must be sent in sealing order. */
class Sealer(private val key: SecretKey) {
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var counter = 0L

    @Synchronized
    fun seal(type: Int, payload: ByteArray): ByteArray {
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, counterNonce(counter++)))
        cipher.updateAAD(byteArrayOf(type.toByte()))
        return cipher.doFinal(payload)
    }
}

/** Decrypts the messages of one direction of one connection; throws if a message is not authentic. */
class Opener(private val key: SecretKey) {
    private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    private var counter = 0L

    @Synchronized
    fun open(type: Int, sealed: ByteArray): ByteArray {
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, counterNonce(counter)))
        cipher.updateAAD(byteArrayOf(type.toByte()))
        val payload = cipher.doFinal(sealed)
        counter++
        return payload
    }
}

private fun counterNonce(counter: Long): ByteArray = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()
