package com.babydroid

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

class IncompatibleVersionException : IOException("incompatible BabyDroid version")
class WrongPasswordException : IOException("wrong password")

/** The two encrypted directions of one established connection. */
class SecureChannel(val sealer: Sealer, val opener: Opener) {

    /** Encrypts and writes one message. Callers must not interleave writes from several threads. */
    fun send(out: DataOutputStream, type: Int, payload: ByteArray) =
        Protocol.write(out, type, sealer.seal(type, payload))

    /**
     * Reads and decrypts one message. Throws [WrongPasswordException] if the other phone
     * rejected our password, and a GeneralSecurityException if the message is not authentic.
     */
    fun receive(input: DataInputStream, maxLength: Int): Pair<Int, ByteArray> {
        val (type, sealed) = Protocol.read(input, maxLength)
        if (type == Protocol.TYPE_AUTH_FAILED) throw WrongPasswordException()
        return type to opener.open(type, sealed)
    }
}

/**
 * Connection set-up, shared by both modes (and kept free of Android classes so it can be
 * unit-tested): version check, key agreement from the password, proof of the password.
 */
object Handshake {
    private const val MAX_HANDSHAKE_MESSAGE = 1024

    /**
     * Baby side. Returns once the parent has proved it knows the password.
     * Throws [IncompatibleVersionException] or [WrongPasswordException] otherwise; nothing but
     * the clear-text hello has been sent to the other phone in that case.
     */
    fun acceptParent(
        input: DataInputStream,
        out: DataOutputStream,
        masterKey: ByteArray,
        salt: ByteArray,
        deviceName: String,
    ): SecureChannel {
        val babyNonce = Crypto.randomBytes(Crypto.NONCE_BYTES)
        Protocol.write(out, Protocol.TYPE_HELLO, Protocol.hello(salt + babyNonce, deviceName))
        out.flush()

        val (helloType, hello) = Protocol.read(input, MAX_HANDSHAKE_MESSAGE)
        if (Protocol.helloVersion(helloType, hello) != Protocol.VERSION || hello.size < 1 + Crypto.NONCE_BYTES) {
            throw IncompatibleVersionException()
        }
        val parentNonce = hello.copyOfRange(1, 1 + Crypto.NONCE_BYTES)
        val channel = SecureChannel(
            Sealer(Crypto.sessionKey(masterKey, babyNonce, parentNonce, Crypto.TO_PARENT)),
            Opener(Crypto.sessionKey(masterKey, babyNonce, parentNonce, Crypto.TO_BABY)),
        )

        val (authType, auth) = Protocol.read(input, MAX_HANDSHAKE_MESSAGE)
        val authentic = authType == Protocol.TYPE_AUTH &&
            runCatching { channel.opener.open(authType, auth) }.getOrNull()?.contentEquals(Crypto.AUTH_TOKEN) == true
        if (!authentic) {
            Protocol.write(out, Protocol.TYPE_AUTH_FAILED, ByteArray(0))
            out.flush()
            throw WrongPasswordException()
        }
        return channel
    }

    /**
     * Parent side. [masterKeyFor] turns the baby's salt into the master key (slow; cache it).
     * A wrong password only shows up on the first [SecureChannel.receive].
     */
    fun connectToBaby(
        input: DataInputStream,
        out: DataOutputStream,
        deviceName: String,
        masterKeyFor: (salt: ByteArray) -> ByteArray,
    ): SecureChannel {
        val parentNonce = Crypto.randomBytes(Crypto.NONCE_BYTES)
        Protocol.write(out, Protocol.TYPE_HELLO, Protocol.hello(parentNonce, deviceName))
        out.flush()

        val (helloType, hello) = Protocol.read(input, MAX_HANDSHAKE_MESSAGE)
        if (Protocol.helloVersion(helloType, hello) != Protocol.VERSION ||
            hello.size < 1 + Crypto.SALT_BYTES + Crypto.NONCE_BYTES
        ) {
            throw IncompatibleVersionException()
        }
        val salt = hello.copyOfRange(1, 1 + Crypto.SALT_BYTES)
        val babyNonce = hello.copyOfRange(1 + Crypto.SALT_BYTES, 1 + Crypto.SALT_BYTES + Crypto.NONCE_BYTES)
        val masterKey = masterKeyFor(salt)
        val channel = SecureChannel(
            Sealer(Crypto.sessionKey(masterKey, babyNonce, parentNonce, Crypto.TO_BABY)),
            Opener(Crypto.sessionKey(masterKey, babyNonce, parentNonce, Crypto.TO_PARENT)),
        )

        // Prove the password; the baby only starts streaming once this checks out.
        channel.send(out, Protocol.TYPE_AUTH, Crypto.AUTH_TOKEN)
        out.flush()
        return channel
    }
}
