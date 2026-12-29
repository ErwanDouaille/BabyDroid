package com.babydroid

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Wire format (both directions) over one TCP connection:
 *   [type: 1 byte][length: int32 big-endian][payload]
 */
object Protocol {
    const val PORT = 47123
    const val SERVICE_TYPE = "_babydroid._tcp."

    /**
     * Bump whenever the wire format or the roles change. Both phones send it first thing
     * (and the baby advertises it on the network) so mismatched app versions are reported
     * instead of silently failing.
     */
    const val VERSION = 3
    const val VERSION_ATTRIBUTE = "v"

    // Hellos are sent in clear, first thing, by both phones:
    //   baby   -> parent: [VERSION: 1 byte][password salt: 16][baby nonce: 16][UTF-8 device name]
    //   parent -> baby:   [VERSION: 1 byte][parent nonce: 16][UTF-8 device name]
    // Every later message is encrypted (see Crypto.kt), except TYPE_AUTH_FAILED.
    const val TYPE_HELLO = 0
    const val TYPE_VIDEO = 1 // payload: one JPEG frame
    const val TYPE_AUDIO = 2 // payload: PCM 16-bit little-endian mono @ SAMPLE_RATE

    const val TYPE_VIDEO_STATE = 3 // baby -> parent, payload: 1 byte, 1 = video is being sent
    const val TYPE_SET_VIDEO = 4 // parent -> baby, payload: 1 byte, 1 = turn video on

    const val TYPE_AUTH = 5 // parent -> baby, payload: Crypto.AUTH_TOKEN; proves the password
    const val TYPE_AUTH_FAILED = 6 // baby -> parent, in clear, empty: wrong password

    fun hello(keyMaterial: ByteArray, deviceName: String): ByteArray =
        byteArrayOf(VERSION.toByte()) + keyMaterial + deviceName.toByteArray()

    fun write(out: java.io.DataOutputStream, type: Int, payload: ByteArray) {
        out.writeByte(type)
        out.writeInt(payload.size)
        out.write(payload)
    }

    /** Reads one message; throws if it is longer than [maxLength] or the stream ends. */
    fun read(input: java.io.DataInputStream, maxLength: Int): Pair<Int, ByteArray> {
        val type = input.readUnsignedByte()
        val length = input.readInt()
        if (length < 0 || length > maxLength) throw java.io.IOException("bad message length")
        val payload = ByteArray(length)
        input.readFully(payload)
        return type to payload
    }

    /** Protocol version announced in a hello payload, or -1 if it is not a valid hello. */
    fun helloVersion(type: Int, payload: ByteArray): Int =
        if (type == TYPE_HELLO && payload.isNotEmpty()) payload[0].toInt() and 0xff else -1

    const val SAMPLE_RATE = 16000
    const val AUDIO_CHUNK_BYTES = 2560 // 80 ms
    const val MAX_PAYLOAD = 4 * 1024 * 1024

    /** Loudness of a PCM16 chunk on a 0..100 scale (0 = -60 dBFS or quieter, 100 = full scale). */
    fun level(pcm: ByteArray, length: Int): Int {
        val samples = length / 2
        if (samples == 0) return 0
        var sum = 0.0
        for (i in 0 until samples) {
            val s = (pcm[2 * i].toInt() and 0xff) or (pcm[2 * i + 1].toInt() shl 8)
            sum += s.toDouble() * s
        }
        val rms = sqrt(sum / samples)
        if (rms < 1.0) return 0
        val db = 20 * log10(rms / 32768.0)
        return (((db + 60.0) / 60.0) * 100.0).toInt().coerceIn(0, 100)
    }
}
