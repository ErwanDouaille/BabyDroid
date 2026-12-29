package com.babydroid

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.GeneralSecurityException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Runs the real baby-side and parent-side handshakes against each other over a local socket. */
class HandshakeTest {
    private val salt = Crypto.randomBytes(Crypto.SALT_BYTES)
    private val babyMaster = Crypto.masterKey("lullaby-42", salt)
    private val executor = Executors.newCachedThreadPool()
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val sockets = mutableListOf<Socket>()

    @After
    fun tearDown() {
        sockets.forEach { runCatching { it.close() } }
        server.close()
        executor.shutdownNow()
    }

    private class End(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val out = DataOutputStream(socket.getOutputStream())
    }

    /** Returns (baby end, parent end) of a fresh connection. */
    private fun connect(): Pair<End, End> {
        val parent = Socket(server.inetAddress, server.localPort).also { it.soTimeout = 5000 }
        val baby = server.accept().also { it.soTimeout = 5000 }
        sockets += listOf(parent, baby)
        return End(baby) to End(parent)
    }

    private fun babyAccepts(end: End): Future<SecureChannel> = executor.submit(Callable {
        Handshake.acceptParent(end.input, end.out, babyMaster, salt, "BabyPhone")
    })

    private fun parentConnects(end: End, password: String): SecureChannel =
        Handshake.connectToBaby(end.input, end.out, "ParentPhone") { Crypto.masterKey(password, it) }

    private fun <T> Future<T>.result(): T = get(10, TimeUnit.SECONDS)

    private fun Future<*>.failure(): Throwable =
        assertThrows(ExecutionException::class.java) { get(10, TimeUnit.SECONDS) }.cause!!

    @Test
    fun `the right password opens an encrypted channel in both directions`() {
        val (baby, parent) = connect()
        val babyChannel = babyAccepts(baby)
        val parentChannel = parentConnects(parent, "lullaby-42")
        val accepted = babyChannel.result()

        accepted.send(baby.out, Protocol.TYPE_VIDEO_STATE, byteArrayOf(1))
        accepted.send(baby.out, Protocol.TYPE_AUDIO, "waah".toByteArray())
        baby.out.flush()
        val (type1, payload1) = parentChannel.receive(parent.input, Protocol.MAX_PAYLOAD)
        assertEquals(Protocol.TYPE_VIDEO_STATE, type1)
        assertArrayEquals(byteArrayOf(1), payload1)
        val (type2, payload2) = parentChannel.receive(parent.input, Protocol.MAX_PAYLOAD)
        assertEquals(Protocol.TYPE_AUDIO, type2)
        assertArrayEquals("waah".toByteArray(), payload2)

        parentChannel.send(parent.out, Protocol.TYPE_SET_VIDEO, byteArrayOf(0))
        parent.out.flush()
        val (type3, payload3) = accepted.receive(baby.input, 1024)
        assertEquals(Protocol.TYPE_SET_VIDEO, type3)
        assertArrayEquals(byteArrayOf(0), payload3)
    }

    @Test
    fun `a wrong password is refused on both phones and nothing is streamed`() {
        val (baby, parent) = connect()
        val babyChannel = babyAccepts(baby)
        val parentChannel = parentConnects(parent, "lullaby-43")

        assertTrue(babyChannel.failure() is WrongPasswordException)
        assertThrows(WrongPasswordException::class.java) { parentChannel.receive(parent.input, Protocol.MAX_PAYLOAD) }
    }

    @Test
    fun `a parent with another protocol version is reported as incompatible`() {
        val (baby, parent) = connect()
        val babyChannel = babyAccepts(baby)
        val oldHello = byteArrayOf((Protocol.VERSION - 1).toByte()) + "OldPhone".toByteArray()
        Protocol.write(parent.out, Protocol.TYPE_HELLO, oldHello)
        parent.out.flush()

        assertTrue(babyChannel.failure() is IncompatibleVersionException)
    }

    @Test
    fun `a baby with another protocol version is reported as incompatible`() {
        val (baby, parent) = connect()
        val newHello = byteArrayOf((Protocol.VERSION + 1).toByte()) + ByteArray(64)
        Protocol.write(baby.out, Protocol.TYPE_HELLO, newHello)
        baby.out.flush()

        assertThrows(IncompatibleVersionException::class.java) { parentConnects(parent, "lullaby-42") }
    }

    @Test
    fun `a phone that is not running BabyDroid is reported as incompatible`() {
        val (baby, parent) = connect()
        val babyChannel = babyAccepts(baby)
        parent.out.write("GET / HTTP/1.1\r\nHost: baby\r\n\r\n".toByteArray())
        parent.out.flush()

        assertTrue(babyChannel.failure() is java.io.IOException)
    }

    @Test
    fun `a parent that skips the password proof gets nothing`() {
        val (baby, parent) = connect()
        val babyChannel = babyAccepts(baby)
        Protocol.write(parent.out, Protocol.TYPE_HELLO, Protocol.hello(Crypto.randomBytes(Crypto.NONCE_BYTES), "Sneaky"))
        Protocol.write(parent.out, Protocol.TYPE_SET_VIDEO, byteArrayOf(1)) // a command without authenticating
        parent.out.flush()

        assertTrue(babyChannel.failure() is WrongPasswordException)
        Protocol.read(parent.input, 1024) // the baby's clear hello
        val (type, payload) = Protocol.read(parent.input, 1024)
        assertEquals(Protocol.TYPE_AUTH_FAILED, type)
        assertEquals(0, payload.size)
    }

    @Test
    fun `a password proof recorded on one connection is useless on another`() {
        // Record what a legitimate parent sends.
        val (baby1, parent1) = connect()
        val first = babyAccepts(baby1)
        parentConnects(parent1, "lullaby-42")
        first.result()

        val (baby2, parent2) = connect()
        val second = babyAccepts(baby2)
        val nonce = Crypto.randomBytes(Crypto.NONCE_BYTES)
        Protocol.write(parent2.out, Protocol.TYPE_HELLO, Protocol.hello(nonce, "Replayer"))
        // An AUTH sealed for other session keys (here: correct password, wrong nonces).
        val stale = Sealer(Crypto.sessionKey(babyMaster, ByteArray(16), nonce, Crypto.TO_BABY))
            .seal(Protocol.TYPE_AUTH, Crypto.AUTH_TOKEN)
        Protocol.write(parent2.out, Protocol.TYPE_AUTH, stale)
        parent2.out.flush()

        assertTrue(second.failure() is WrongPasswordException)
    }

    @Test
    fun `traffic altered on the way is detected by the parent`() {
        val (baby, parent) = connect()
        val babyChannel = babyAccepts(baby)
        val parentChannel = parentConnects(parent, "lullaby-42")
        val accepted = babyChannel.result()

        val sealed = accepted.sealer.seal(Protocol.TYPE_AUDIO, "waah".toByteArray())
        sealed[0] = (sealed[0].toInt() xor 1).toByte()
        Protocol.write(baby.out, Protocol.TYPE_AUDIO, sealed)
        baby.out.flush()

        assertThrows(GeneralSecurityException::class.java) { parentChannel.receive(parent.input, Protocol.MAX_PAYLOAD) }
    }
}
