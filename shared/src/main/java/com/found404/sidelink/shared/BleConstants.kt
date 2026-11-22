package com.found404.sidelink.shared

import java.util.UUID

/** GATT layout shared by the watch (server) and the phone (client). */
object BleConstants {
    /** Primary service. Advertised by the watch so the phone can find it by UUID. */
    val SERVICE_UUID: UUID = UUID.fromString("8ce255c0-200a-11ec-9621-0242ac130010")

    /** Phone -> watch. Write / Write Without Response. */
    val RX_CHAR_UUID: UUID = UUID.fromString("8ce255c0-200a-11ec-9621-0242ac130011")

    /** Watch -> phone. Notify. */
    val TX_CHAR_UUID: UUID = UUID.fromString("8ce255c0-200a-11ec-9621-0242ac130012")

    /** Standard Client Characteristic Configuration Descriptor. */
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val REQUESTED_MTU = 517

    /**
     * Require an encrypted (bonded) link to write RX or subscribe to TX. The notification stream is
     * private, and a GATT server with a known service UUID can be reached by anyone nearby.
     */
    const val REQUIRE_ENCRYPTION = true

    /** ATT header overhead: payload per packet = MTU - 3. */
    const val ATT_OVERHEAD = 3

    /** ATT caps an attribute value at 512 bytes, even when the MTU would allow more (MTU 517 -> 514). */
    const val MAX_ATTRIBUTE_BYTES = 512

    /** Largest chunk that can be written or notified in one packet at the given MTU. */
    fun chunkSize(mtu: Int): Int = minOf(mtu - ATT_OVERHEAD, MAX_ATTRIBUTE_BYTES).coerceAtLeast(20)
}
