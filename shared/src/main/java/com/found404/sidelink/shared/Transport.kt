package com.found404.sidelink.shared

import kotlinx.coroutines.flow.StateFlow

/**
 * Link state as seen by the app layer. Transport-agnostic.
 *
 * CONNECTING means "link is not up yet, but we are working on it": a client is dialling out,
 * or a server/peripheral is waiting for the peer to show up.
 */
enum class TransportState { DISCONNECTED, CONNECTING, CONNECTED }

/**
 * A bidirectional channel that carries whole JSON messages (one message = one String) between
 * phone and watch. Everything about *how* the bytes move (RFCOMM sockets, BLE GATT, framing,
 * keep-alive, reconnects) lives behind this interface. The app layer only builds and parses
 * messages and handles delivery logic (acks, sync, throttling).
 *
 * Roles (who dials, who listens) differ per implementation and per side, so connection
 * targets and tuning knobs are NOT part of this interface; configure the concrete class.
 */
interface Transport {
    val state: StateFlow<TransportState>

    /** Human-readable reason for the last failure, or null when healthy. */
    val lastError: StateFlow<String?>

    /**
     * Invoked once per complete incoming message, on a background thread. Transport-internal
     * traffic (keep-alive etc.) is consumed by the transport and never delivered here.
     */
    var onMessage: ((String) -> Unit)?

    /** Fire-and-forget. Silently dropped if the link is down; failures tear the link down. */
    fun send(message: String)

    /** Begin connecting (client) or listening (server). Safe to call repeatedly. */
    fun start()

    /** Drop the link and stop trying. Can be started again with [start]. */
    fun stop()
}
