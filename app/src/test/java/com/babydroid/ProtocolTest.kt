package com.babydroid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import kotlin.math.PI
import kotlin.math.sin

class ProtocolTest {

    private fun tone(amplitude: Int): ByteArray {
        val pcm = ByteArray(Protocol.AUDIO_CHUNK_BYTES)
        for (i in 0 until pcm.size / 2) {
            val sample = (amplitude * sin(2 * PI * 440 * i / Protocol.SAMPLE_RATE)).toInt()
            pcm[2 * i] = (sample and 0xff).toByte()
            pcm[2 * i + 1] = (sample shr 8).toByte()
        }
        return pcm
    }

    @Test
    fun `silence has level zero`() {
        assertEquals(0, Protocol.level(ByteArray(Protocol.AUDIO_CHUNK_BYTES), Protocol.AUDIO_CHUNK_BYTES))
        assertEquals(0, Protocol.level(ByteArray(0), 0))
    }

    @Test
    fun `level grows with loudness and stays in range`() {
        val levels = listOf(50, 500, 5000, 32767).map { Protocol.level(tone(it), Protocol.AUDIO_CHUNK_BYTES) }
        assertEquals(levels.sorted(), levels)
        assertEquals(levels.distinct(), levels)
        assertTrue(levels.all { it in 0..100 })
        assertTrue("full scale should be near the top", levels.last() >= 90)
    }

    @Test
    fun `quiet and loud tones fall on either side of the default threshold`() {
        assertTrue(Protocol.level(tone(100), Protocol.AUDIO_CHUNK_BYTES) < 60)
        assertTrue(Protocol.level(tone(12000), Protocol.AUDIO_CHUNK_BYTES) >= 60)
    }

    @Test
    fun `negative samples are read as signed`() {
        val pcm = ByteArray(200)
        for (i in 0 until 100) { pcm[2 * i] = 0x00; pcm[2 * i + 1] = 0x80.toByte() } // -32768
        assertEquals(100, Protocol.level(pcm, pcm.size))
    }

    @Test
    fun `messages survive a write and read round trip`() {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        Protocol.write(out, Protocol.TYPE_AUDIO, byteArrayOf(1, 2, 3))
        Protocol.write(out, Protocol.TYPE_VIDEO, ByteArray(0))
        val input = DataInputStream(ByteArrayInputStream(bytes.toByteArray()))

        val (type1, payload1) = Protocol.read(input, 16)
        assertEquals(Protocol.TYPE_AUDIO, type1)
        assertArrayEquals(byteArrayOf(1, 2, 3), payload1)
        val (type2, payload2) = Protocol.read(input, 16)
        assertEquals(Protocol.TYPE_VIDEO, type2)
        assertEquals(0, payload2.size)
        assertThrows(EOFException::class.java) { Protocol.read(input, 16) }
    }

    @Test
    fun `oversized and negative lengths are rejected before allocating`() {
        fun header(length: Int) = ByteArrayOutputStream().also {
            DataOutputStream(it).apply { writeByte(Protocol.TYPE_VIDEO); writeInt(length) }
        }.toByteArray()
        assertThrows(IOException::class.java) {
            Protocol.read(DataInputStream(ByteArrayInputStream(header(17))), 16)
        }
        assertThrows(IOException::class.java) {
            Protocol.read(DataInputStream(ByteArrayInputStream(header(-1))), 16)
        }
        assertThrows(IOException::class.java) {
            Protocol.read(DataInputStream(ByteArrayInputStream(header(Int.MAX_VALUE))), Protocol.MAX_PAYLOAD)
        }
    }

    @Test
    fun `hello carries the protocol version first`() {
        val hello = Protocol.hello(byteArrayOf(9, 9), "Pixel")
        assertEquals(Protocol.VERSION, Protocol.helloVersion(Protocol.TYPE_HELLO, hello))
        assertEquals(-1, Protocol.helloVersion(Protocol.TYPE_AUDIO, hello))
        assertEquals(-1, Protocol.helloVersion(Protocol.TYPE_HELLO, ByteArray(0)))
    }
}
