package com.found404.sidelink.shared

import java.nio.ByteBuffer

/**
 * Turns discrete messages into a byte stream and back, so a message of any size can be cut into
 * MTU-sized GATT packets and reassembled on the other side. GATT delivers packets in order on a
 * single connection, so a plain length prefix is enough: [len: u32 big-endian][payload].
 *
 * Packet boundaries do not matter. Chunk the encoded bytes however the MTU requires.
 */
object LengthPrefixedFramer {
    const val MAX_MESSAGE_BYTES = 4 * 1024 * 1024

    fun encode(message: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(4 + message.size)
        out.putInt(message.size)
        out.put(message)
        return out.array()
    }

    /** Split already-encoded bytes into chunks of at most [chunkSize] bytes. */
    fun chunk(encoded: ByteArray, chunkSize: Int): List<ByteArray> {
        require(chunkSize > 0)
        val chunks = ArrayList<ByteArray>((encoded.size + chunkSize - 1) / chunkSize)
        var pos = 0
        while (pos < encoded.size) {
            val end = minOf(pos + chunkSize, encoded.size)
            chunks.add(encoded.copyOfRange(pos, end))
            pos = end
        }
        return chunks
    }
}

/** Feed it incoming packets; it returns every message completed by that packet. Not thread-safe. */
class FrameReassembler {
    private var buf = ByteArray(1024)
    private var len = 0

    /** @throws IllegalStateException if the stream is corrupt (the link should be dropped). */
    fun feed(chunk: ByteArray): List<ByteArray> {
        if (len + chunk.size > buf.size) {
            buf = buf.copyOf(maxOf(buf.size * 2, len + chunk.size))
        }
        System.arraycopy(chunk, 0, buf, len, chunk.size)
        len += chunk.size

        val out = ArrayList<ByteArray>(1)
        var pos = 0
        while (len - pos >= 4) {
            val n = ByteBuffer.wrap(buf, pos, 4).int
            if (n < 0 || n > LengthPrefixedFramer.MAX_MESSAGE_BYTES) {
                reset()
                throw IllegalStateException("bad frame length $n")
            }
            if (len - pos - 4 < n) break
            out.add(buf.copyOfRange(pos + 4, pos + 4 + n))
            pos += 4 + n
        }
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, len - pos)
            len -= pos
        }
        return out
    }

    fun reset() {
        len = 0
    }
}
