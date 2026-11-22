package com.found404.sidelink.communication

import com.found404.sidelink.shared.Transport
import com.found404.sidelink.shared.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Listens on several transports at once (RFCOMM and BLE) and presents them as one. The phone's
 * setting decides which one it connects on; whichever is connected carries the traffic. This is
 * what lets the watch app serve both an old and a new phone without a setting of its own.
 */
class CompositeServerTransport(private vararg val parts: Transport) : Transport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** The part that connected most recently, so a phone that switches transport is answered on the new one. */
    @Volatile private var preferred: Transport? = null

    init {
        parts.forEach { part ->
            scope.launch {
                part.state.collect { if (it == TransportState.CONNECTED) preferred = part }
            }
        }
    }

    override val state: StateFlow<TransportState> =
        combine(parts.map { it.state }) { states ->
            when {
                states.any { it == TransportState.CONNECTED } -> TransportState.CONNECTED
                states.any { it == TransportState.CONNECTING } -> TransportState.CONNECTING
                else -> TransportState.DISCONNECTED
            }
        }.stateIn(scope, SharingStarted.Eagerly, TransportState.DISCONNECTED)

    override val lastError: StateFlow<String?> =
        combine(parts.map { it.lastError }) { errors ->
            // While something is connected an error from the idle transport is just noise.
            if (parts.any { it.state.value == TransportState.CONNECTED }) null else errors.firstOrNull { it != null }
        }.stateIn(scope, SharingStarted.Eagerly, null)

    override var onMessage: ((String) -> Unit)? = null
        set(value) {
            field = value
            parts.forEach { it.onMessage = value }
        }

    override fun send(message: String) {
        val target = preferred?.takeIf { it.state.value == TransportState.CONNECTED }
            ?: parts.firstOrNull { it.state.value == TransportState.CONNECTED }
        target?.send(message)
    }

    override fun start() = parts.forEach { it.start() }

    override fun stop() = parts.forEach { it.stop() }
}
