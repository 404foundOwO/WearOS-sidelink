package com.found404.sidelink.communication

import android.util.Log
import com.found404.sidelink.shared.ClientTransport
import com.found404.sidelink.shared.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn

/**
 * Presents one transport to the manager while letting the user choose RFCOMM or BLE at runtime.
 * Switching stops the old transport and connects the new one to the same watch, so the manager's
 * state flows go DISCONNECTED -> CONNECTING -> CONNECTED and it re-sends `hello` as usual.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SwitchingClientTransport(
    private val rfcomm: RfcommClientTransport,
    private val ble: BleClientTransport
) : ClientTransport {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val active = MutableStateFlow<ClientTransport>(rfcomm)

    @Volatile private var address: String? = null

    override val state: StateFlow<TransportState> =
        active.flatMapLatest { it.state }.stateIn(scope, SharingStarted.Eagerly, TransportState.DISCONNECTED)

    override val lastError: StateFlow<String?> =
        active.flatMapLatest { it.lastError }.stateIn(scope, SharingStarted.Eagerly, null)

    override var onMessage: ((String) -> Unit)? = null
        set(value) {
            field = value
            rfcomm.onMessage = value
            ble.onMessage = value
        }

    // Tuning knobs. HFP only exists for RFCOMM.
    var autoReconnectEnabled: Boolean
        get() = rfcomm.autoReconnectEnabled
        set(v) { rfcomm.autoReconnectEnabled = v; ble.autoReconnectEnabled = v }
    var firstRetryDelayMs: Long
        get() = rfcomm.firstRetryDelayMs
        set(v) { rfcomm.firstRetryDelayMs = v; ble.firstRetryDelayMs = v }
    var keepAliveIntervalSec: Int
        get() = rfcomm.keepAliveIntervalSec
        set(v) { rfcomm.keepAliveIntervalSec = v; ble.keepAliveIntervalSec = v }
    var connectHfpEnabled: Boolean
        get() = rfcomm.connectHfpEnabled
        set(v) { rfcomm.connectHfpEnabled = v }

    val usingBle: Boolean get() = active.value === ble

    /** Choose the transport. If the choice changes, the old one stops and the new one connects. */
    fun select(useBle: Boolean) {
        val target: ClientTransport = if (useBle) ble else rfcomm
        val old = active.value
        if (target === old) return
        Log.i(TAG, "switching transport to ${if (useBle) "BLE" else "RFCOMM"}")
        old.stop()
        active.value = target
        address?.let { target.connectTo(it) }
    }

    override fun start() = active.value.start()
    override fun stop() = active.value.stop()
    override fun send(message: String) = active.value.send(message)

    override fun connectTo(address: String) {
        this.address = address
        active.value.connectTo(address)
    }

    override fun connectNow() = active.value.connectNow()

    override fun release() {
        rfcomm.release()
        ble.release()
        scope.cancel()
    }

    private companion object {
        const val TAG = "SidelinkTransportSwitch"
    }
}
