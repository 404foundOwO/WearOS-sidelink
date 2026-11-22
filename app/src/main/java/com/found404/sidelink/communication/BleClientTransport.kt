package com.found404.sidelink.communication

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import com.found404.sidelink.shared.BleConstants
import com.found404.sidelink.shared.CommunicationConstants
import com.found404.sidelink.shared.ClientTransport
import com.found404.sidelink.shared.FrameReassembler
import com.found404.sidelink.shared.LengthPrefixedFramer
import com.found404.sidelink.shared.TransportState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject

/**
 * Phone-side BLE GATT transport (central). Connects straight to the watch it already knows (no
 * scanning): the first attempt and every manual connect use a direct connect; after a working
 * session drops, the next attempt uses autoConnect so Android reconnects in the background when the
 * watch advertises again, at no scan cost to us.
 *
 * Messages are length-prefixed frames, chunked to min(MTU-3, 512) bytes and written without
 * response, one write in flight at a time. Dead links are detected by the GATT supervision
 * timeout, so there is no application keep-alive.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BleClientTransport(private val context: Context) : ClientTransport {
    private val appContext = context.applicationContext
    private val adapter: BluetoothAdapter? =
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Tuning knobs, fed from settings by the owner
    @Volatile var autoReconnectEnabled = true
    @Volatile var firstRetryDelayMs = 800L
    @Volatile var keepAliveIntervalSec = 45

    private val _state = MutableStateFlow(TransportState.DISCONNECTED)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile override var onMessage: ((String) -> Unit)? = null

    @Volatile private var isRunning = false
    @Volatile private var lastAddress: String? = null
    @Volatile private var skipNextDelay = false
    @Volatile private var preferAutoConnect = false
    private var retryCount = 0
    private var connectJob: Job? = null

    /**
     * Identifies the current connect loop. Every (re)schedule and every stop bumps it, and a loop that
     * finds it changed exits at once. Cancellation alone is not enough: the old loop may be between
     * suspension points, and it must never touch the new loop's GATT object or state.
     */
    private val generation = AtomicInteger(0)

    // Per-attempt link state. Callbacks arrive on binder threads, so guard with [lock].
    private val lock = Any()
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var rx: BluetoothGattCharacteristic? = null
    @Volatile private var mtu = 23
    private var ready: CompletableDeferred<Boolean>? = null
    private var ended: CompletableDeferred<Unit>? = null
    private val reassembler = FrameReassembler()
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeInFlight = false
    private var busyRetries = 0
    private var heartbeatJob: Job? = null
    @Volatile private var pongDeferred: CompletableDeferred<Unit>? = null

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            if (st == BluetoothAdapter.STATE_ON && isRunning && _state.value != TransportState.CONNECTED) {
                Log.d(TAG, "Bluetooth turned ON, reconnecting")
                connectNow()
            }
        }
    }

    init {
        appContext.registerReceiver(bluetoothStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    // ── Transport / ClientTransport ───────────────────────────────────────────

    override fun start() = connectNow()

    override fun connectTo(address: String) = scheduleConnection(address, immediate = true)

    override fun connectNow() {
        val address = lastAddress ?: return
        scheduleConnection(address, immediate = true)
    }

    override fun stop() {
        Log.d(TAG, "BLE: stop")
        isRunning = false
        generation.incrementAndGet()
        connectJob?.cancel()
        connectJob = null
        teardown()
        _state.value = TransportState.DISCONNECTED
    }

    override fun release() {
        stop()
        try {
            appContext.unregisterReceiver(bluetoothStateReceiver)
        } catch (_: Exception) {
        }
        scope.cancel()
    }

    override fun send(message: String) {
        if (_state.value != TransportState.CONNECTED) return
        val encoded = LengthPrefixedFramer.encode(message.toByteArray(Charsets.UTF_8))
        val chunks = LengthPrefixedFramer.chunk(encoded, BleConstants.chunkSize(mtu))
        // addAll under the lock keeps whole messages together: frames never interleave.
        synchronized(lock) { writeQueue.addAll(chunks) }
        pumpWrite()
    }

    // ── Connection loop ───────────────────────────────────────────────────────

    private fun scheduleConnection(address: String, immediate: Boolean) {
        Log.d(TAG, "BLE: scheduleConnection $address immediate=$immediate")
        isRunning = true
        lastAddress = address
        if (immediate) {
            skipNextDelay = true
            retryCount = 0
            preferAutoConnect = false // a manual connect wants a direct, fast attempt
        }
        val gen = generation.incrementAndGet()
        connectJob?.cancel()
        connectJob = scope.launch {
            val current = { isRunning && generation.get() == gen }
            while (current()) {
                _state.value = TransportState.CONNECTING
                val useAuto = preferAutoConnect
                preferAutoConnect = false
                val ok = attempt(address, useAuto)
                if (!current()) return@launch // superseded while connecting: leave everything to the new loop
                if (ok) {
                    retryCount = 0
                    _lastError.value = null
                    _state.value = TransportState.CONNECTED
                    startHeartbeat() // after CONNECTED is set: the heartbeat only runs while connected
                    // Park until the link drops, then come back with autoConnect.
                    val gone = synchronized(lock) { ended }
                    gone?.await()
                    if (!current()) return@launch
                    teardown()
                    _state.value = TransportState.DISCONNECTED
                    preferAutoConnect = true
                } else {
                    teardown()
                    _state.value = TransportState.DISCONNECTED
                }

                if (!current()) return@launch
                if (preferAutoConnect) continue // the next attempt waits for the watch itself
                if (!autoReconnectEnabled && !skipNextDelay) {
                    Log.d(TAG, "BLE: auto-reconnect disabled, waiting for manual connect")
                    break
                }
                if (skipNextDelay) {
                    skipNextDelay = false
                    retryCount = 0
                } else {
                    val delayMs = if (retryCount == 0) firstRetryDelayMs
                    else (1000L * (1 shl retryCount.coerceAtMost(5))).coerceAtMost(30_000L)
                    Log.d(TAG, "BLE: retrying in ${delayMs}ms (attempt #$retryCount)")
                    delay(delayMs) // cancellation propagates: a superseded loop ends here
                    retryCount++
                }
            }
        }
    }

    /** Connect, negotiate MTU, discover services, subscribe. True when the link is ready for messages. */
    private suspend fun attempt(address: String, autoConnect: Boolean): Boolean {
        val ad = adapter
        if (ad == null || !ad.isEnabled) {
            _lastError.value = "Bluetooth disabled"
            return false
        }
        val device = try {
            ad.getRemoteDevice(address)
        } catch (e: Exception) {
            _lastError.value = "Invalid device address"
            return false
        }
        teardown()
        val readyDeferred = CompletableDeferred<Boolean>()
        val endedDeferred = CompletableDeferred<Unit>()
        synchronized(lock) {
            ready = readyDeferred
            ended = endedDeferred
        }
        Log.d(TAG, "BLE: connecting to $address autoConnect=$autoConnect")
        gatt = device.connectGatt(appContext, autoConnect, callback, BluetoothDevice.TRANSPORT_LE)
        if (gatt == null) {
            _lastError.value = "Could not start BLE connection"
            return false
        }
        val ok = try {
            if (autoConnect) readyDeferred.await() else withTimeout(CONNECT_TIMEOUT_MS) { readyDeferred.await() }
        } catch (e: TimeoutCancellationException) {
            Log.w(TAG, "BLE: connect timed out")
            false
        }
        if (!ok && _lastError.value == null) {
            _lastError.value = "Could not reach watch — open Sidelink on the watch and try Connect"
        }
        if (ok) {
            // Fast connection parameters for the initial sync, then back to the low-power default.
            scope.launch {
                delay(HIGH_PRIORITY_MS)
                if (gatt != null && _state.value == TransportState.CONNECTED) {
                    try { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) } catch (_: Exception) {}
                }
            }
        }
        return ok
    }

    /**
     * End-to-end liveness. The GATT supervision timeout only notices radio loss; if the watch app
     * dies while Android keeps the link up, nothing else would tell us. Ping, expect a pong, and if
     * none comes, end the session so the loop reconnects from scratch.
     */
    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive && _state.value == TransportState.CONNECTED) {
                delay(keepAliveIntervalSec.coerceIn(15, 120) * 1000L)
                val pong = CompletableDeferred<Unit>()
                pongDeferred = pong
                send(PING)
                try {
                    withTimeout(PONG_TIMEOUT_MS) { pong.await() }
                } catch (e: TimeoutCancellationException) {
                    Log.w(TAG, "BLE: no pong from the watch, ending session")
                    _lastError.value = "The watch stopped answering"
                    synchronized(lock) { ended?.complete(Unit) }
                    return@launch
                }
            }
        }
    }

    /** Keep-alive traffic is handled here; everything else goes up to [onMessage]. */
    private fun dispatch(text: String) {
        if (text.length <= SHORT_MESSAGE_MAX) {
            val type = try { JSONObject(text).optString(CommunicationConstants.KEY_TYPE) } catch (_: Exception) { "" }
            when (type) {
                CommunicationConstants.TYPE_PONG -> { pongDeferred?.complete(Unit); return }
                CommunicationConstants.TYPE_PING -> {
                    send(JSONObject().put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_PONG).toString())
                    return
                }
            }
        }
        onMessage?.invoke(text)
    }

    private fun teardown() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        val g: BluetoothGatt?
        synchronized(lock) {
            g = gatt
            gatt = null
            rx = null
            writeQueue.clear()
            writeInFlight = false
            busyRetries = 0
            ready?.complete(false)
            ended?.complete(Unit)
        }
        reassembler.reset()
        mtu = 23
        try {
            g?.disconnect()
        } catch (_: Exception) {
        }
        try {
            g?.close() // always close: reusing a GATT object after an error causes stuck states (status 133)
        } catch (_: Exception) {
        }
    }

    // ── GATT callbacks ────────────────────────────────────────────────────────

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return // stale callback from an object we already closed
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "BLE: connected, requesting MTU ${BleConstants.REQUESTED_MTU}")
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                if (!g.requestMtu(BleConstants.REQUESTED_MTU)) g.discoverServices()
            } else {
                Log.d(TAG, "BLE: disconnected status=$status")
                if (status != BluetoothGatt.GATT_SUCCESS) _lastError.value = "Bluetooth error $status"
                synchronized(lock) {
                    ready?.complete(false)
                    ended?.complete(Unit)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (g !== gatt) return
            mtu = newMtu
            Log.d(TAG, "BLE: MTU=$newMtu status=$status")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            val service = g.getService(BleConstants.SERVICE_UUID)
            val rxChar = service?.getCharacteristic(BleConstants.RX_CHAR_UUID)
            val txChar = service?.getCharacteristic(BleConstants.TX_CHAR_UUID)
            val cccd = txChar?.getDescriptor(BleConstants.CCCD_UUID)
            if (status != BluetoothGatt.GATT_SUCCESS || rxChar == null || txChar == null || cccd == null) {
                Log.e(TAG, "BLE: Sidelink service not found on the watch (status=$status)")
                _lastError.value = "The watch is not running Sidelink"
                synchronized(lock) { ready?.complete(false) }
                return
            }
            rx = rxChar
            g.setCharacteristicNotification(txChar, true)
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (!g.writeDescriptor(cccd)) {
                _lastError.value = "Could not subscribe to the watch"
                synchronized(lock) { ready?.complete(false) }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.d(TAG, "BLE: subscribed, link ready")
                synchronized(lock) { ready?.complete(true) }
            } else {
                Log.e(TAG, "BLE: subscribe failed status=$status")
                // 5 = insufficient authentication, 15 = insufficient encryption
                _lastError.value = if (status == 5 || status == 15) {
                    "The watch needs a secure link: pair the watch with this phone in Bluetooth settings"
                } else {
                    "Could not subscribe to the watch (status $status)"
                }
                synchronized(lock) { ready?.complete(false) }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "BLE: write status=$status")
            synchronized(lock) { writeInFlight = false }
            pumpWrite()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (g !== gatt) return
            val value = c.value ?: return
            val messages = try {
                reassembler.feed(value)
            } catch (e: Exception) {
                Log.e(TAG, "BLE: corrupt stream: ${e.message}, dropping link")
                scope.launch { teardown() }
                return
            }
            for (m in messages) dispatch(String(m, Charsets.UTF_8))
        }
    }

    /** One write in flight at a time; the next goes out from onCharacteristicWrite. */
    private fun pumpWrite() {
        val g = gatt ?: return
        val characteristic = rx ?: return
        val chunk = synchronized(lock) {
            if (writeInFlight || writeQueue.isEmpty()) return
            writeInFlight = true
            writeQueue.removeFirst()
        }
        characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        characteristic.value = chunk
        if (!g.writeCharacteristic(characteristic)) {
            // Stack busy: put the chunk back and retry shortly; give up on a link that never frees up.
            val giveUp = synchronized(lock) {
                writeQueue.addFirst(chunk)
                writeInFlight = false
                ++busyRetries > MAX_BUSY_RETRIES
            }
            if (giveUp) {
                Log.e(TAG, "BLE: stack stuck busy, dropping link")
                scope.launch { teardown() }
            } else {
                scope.launch { delay(5); pumpWrite() }
            }
        } else {
            busyRetries = 0
        }
    }

    private companion object {
        const val TAG = "SidelinkPhoneBLE"
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val HIGH_PRIORITY_MS = 5_000L
        const val MAX_BUSY_RETRIES = 400 // ~2 s of 5 ms retries
        const val PONG_TIMEOUT_MS = 8_000L
        const val SHORT_MESSAGE_MAX = 64
        val PING = JSONObject().put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_PING).toString()
    }
}
