package com.found404.sidelink.shared

import java.nio.ByteBuffer

/**
 * Tiny message set for the throw-away GATT throughput probe (debug builds only use it).
 *   DATA    [1][pattern bytes...]           either direction
 *   ACK     [2][ok:1][len:u32]              watch -> phone, after receiving a DATA
 *   REQUEST [3][size:u32]                   phone -> watch, asks the watch to send DATA of that size
 */
object BleProbeProtocol {
    const val T_DATA: Byte = 1
    const val T_ACK: Byte = 2
    const val T_REQUEST: Byte = 3

    private fun patternByte(i: Int): Byte = ((i * 31 + 7) and 0xFF).toByte()

    fun data(size: Int): ByteArray {
        val b = ByteArray(size + 1)
        b[0] = T_DATA
        for (i in 0 until size) b[i + 1] = patternByte(i)
        return b
    }

    /** True if [msg] is a DATA message whose body matches the expected pattern. */
    fun verifyData(msg: ByteArray): Boolean {
        if (msg.isEmpty() || msg[0] != T_DATA) return false
        for (i in 1 until msg.size) if (msg[i] != patternByte(i - 1)) return false
        return true
    }

    fun ack(ok: Boolean, len: Int): ByteArray =
        ByteBuffer.allocate(6).put(T_ACK).put(if (ok) 1 else 0).putInt(len).array()

    fun request(size: Int): ByteArray =
        ByteBuffer.allocate(5).put(T_REQUEST).putInt(size).array()

    fun ackOk(msg: ByteArray): Boolean = msg.size >= 2 && msg[1].toInt() == 1
    fun ackLen(msg: ByteArray): Int = ByteBuffer.wrap(msg, 2, 4).int
    fun requestSize(msg: ByteArray): Int = ByteBuffer.wrap(msg, 1, 4).int
}
