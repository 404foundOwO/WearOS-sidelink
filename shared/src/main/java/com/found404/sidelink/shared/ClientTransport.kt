package com.found404.sidelink.shared

/** A transport that dials out to a known device (the phone side). */
interface ClientTransport : Transport {
    /** Point the transport at [address] and connect right away. */
    fun connectTo(address: String)

    /** Reconnect to the last address immediately, bypassing any backoff. */
    fun connectNow()

    /** Process shutdown only. The transport cannot be reused afterwards. */
    fun release()
}
