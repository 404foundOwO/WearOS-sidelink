package com.found404.sidelink.communication

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import com.found404.sidelink.shared.CommunicationConstants
import com.found404.sidelink.shared.ClientTransport
import com.found404.sidelink.shared.TransportState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter

/**
 * Phone-side RFCOMM transport: dials the watch, keeps the link alive with ping/pong,
 * and reconnects with backoff. Messages are newline-delimited JSON.
 *
 * Owns everything socket-related, including the optional HFP "show as connected" hack.
 */
class RfcommClientTransport(private val context: Context) : ClientTransport {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val socketMutex = Mutex()

    private var clientSocket: BluetoothSocket? = null
    private var writer: PrintWriter? = null
    private var reader: BufferedReader? = null
    private var readJob: Job? = null

    private var isRunning = false
    private var lastAddress: String? = null
    private var connectJob: Job? = null
    private var heartbeatJob: Job? = null
    private var pongDeferred: CompletableDeferred<Unit>? = null
    @Volatile private var skipNextDelay = false
    private var retryCount = 0
    private var hfpProxy: BluetoothHeadset? = null

    // Tuning knobs, fed from settings by the owner
    @Volatile var autoReconnectEnabled = true
    @Volatile var keepAliveIntervalSec = 45
    @Volatile var firstRetryDelayMs = 800L
    @Volatile var connectHfpEnabled = false

    private val _state = MutableStateFlow(TransportState.DISCONNECTED)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile override var onMessage: ((String) -> Unit)? = null

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val btState = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (btState == BluetoothAdapter.STATE_ON && isRunning && _state.value != TransportState.CONNECTED) {
                    Log.d(TAG, "Bluetooth turned ON, forcing reconnect")
                    connectNow()
                }
            }
        }
    }

    init {
        context.registerReceiver(bluetoothStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
    }

    // ── Transport ─────────────────────────────────────────────────────────────

    /** Reconnect to the last target immediately, bypassing backoff. */
    override fun start() = connectNow()

    override fun stop() {
        Log.d(TAG, "CLIENT: stop")
        isRunning = false
        connectJob?.cancel()
        connectJob = null
        teardownSocket()
    }

    override fun send(message: String) {
        synchronized(this) {
            try {
                writer?.println(message) ?: return
            } catch (e: Exception) {
                Log.e(TAG, "CLIENT: send failed: ${e.message}")
                scope.launch { teardownSocket() }
            }
        }
    }

    // ── RFCOMM-specific API ───────────────────────────────────────────────────

    /** Point the transport at a watch and connect right away. */
    override fun connectTo(address: String) {
        scheduleConnection(address, immediate = true)
    }

    /** User tapped Connect: bypass backoff and retry immediately. */
    override fun connectNow() {
        val address = lastAddress ?: return
        scheduleConnection(address, immediate = true)
    }

    /** Process shutdown only. The transport cannot be reused afterwards. */
    override fun release() {
        stop()
        try {
            context.unregisterReceiver(bluetoothStateReceiver)
        } catch (_: Exception) {
        }
        scope.cancel()
    }

    // ── Connection loop ───────────────────────────────────────────────────────

    private fun scheduleConnection(address: String, immediate: Boolean) {
        Log.d(TAG, "CLIENT: scheduleConnection $address immediate=$immediate")
        val sameTarget = lastAddress == address
        isRunning = true
        lastAddress = address
        if (immediate) {
            skipNextDelay = true
            retryCount = 0
        }

        val alreadyConnecting = connectJob?.isActive == true &&
            _state.value == TransportState.CONNECTING &&
            sameTarget && !immediate
        if (alreadyConnecting) {
            Log.d(TAG, "CLIENT: already connecting to $address, skipping duplicate")
            return
        }

        connectJob?.cancel()
        connectJob = scope.launch {
            while (isRunning) {
                _state.value = TransportState.CONNECTING
                if (tryConnect(address)) {
                    retryCount = 0
                    _state.value = TransportState.CONNECTED
                    while (isRunning && _state.value == TransportState.CONNECTED) {
                        delay(500)
                    }
                } else if (isRunning) {
                    _state.value = TransportState.DISCONNECTED
                }

                if (!isRunning || _state.value == TransportState.CONNECTED) continue
                if (!autoReconnectEnabled && !skipNextDelay) {
                    Log.d(TAG, "CLIENT: auto-reconnect disabled, waiting for manual connect")
                    break
                }

                if (skipNextDelay) {
                    skipNextDelay = false
                    retryCount = 0
                    Log.d(TAG, "CLIENT: retrying immediately")
                } else {
                    val delayMs = when {
                        retryCount == 0 -> firstRetryDelayMs
                        else -> (1000L * (1 shl retryCount.coerceAtMost(5))).coerceAtMost(30000L)
                    }
                    Log.d(TAG, "CLIENT: retrying in ${delayMs}ms (attempt #$retryCount)")
                    try {
                        delay(delayMs)
                    } catch (_: CancellationException) {
                        if (!isRunning) break
                        continue
                    }
                    retryCount++
                }
            }
        }
    }

    private suspend fun tryConnect(address: String): Boolean = socketMutex.withLock {
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
            Log.w(TAG, "CLIENT: Bluetooth disabled")
            _lastError.value = "Bluetooth disabled"
            return false
        }

        Log.d(TAG, "CLIENT: attempting connection to $address")
        val device = try {
            bluetoothAdapter.getRemoteDevice(address)
        } catch (e: Exception) {
            Log.e(TAG, "CLIENT: invalid address $address")
            _lastError.value = "Invalid device address"
            return false
        }

        try {
            bluetoothAdapter.cancelDiscovery()
        } catch (_: Exception) {
        }

        val methods = listOf(
            "reflection-ch1" to suspend {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.java)
                m.invoke(device, 1) as BluetoothSocket
            },
            "insecure-uuid" to suspend {
                device.createInsecureRfcommSocketToServiceRecord(CommunicationConstants.UUID_NOTIF_MIRROR)
            }
        )

        for ((label, factory) in methods) {
            try {
                teardownSocket()

                val socket = factory()
                clientSocket = socket

                Log.d(TAG, "CLIENT: connecting via $label...")
                withTimeout(CONNECT_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) { socket.connect() }
                }

                writer = PrintWriter(BufferedWriter(OutputStreamWriter(socket.outputStream)), true)
                reader = BufferedReader(InputStreamReader(socket.inputStream))

                val handshake = CompletableDeferred<Unit>()
                pongDeferred = handshake

                readJob = scope.launch {
                    try {
                        while (isActive && isRunning) {
                            val line = reader?.readLine() ?: break
                            if (line.isNotBlank()) dispatchIncomingLine(line)
                        }
                    } catch (e: Exception) {
                        Log.d(TAG, "CLIENT: read loop ended: ${e.message}")
                    } finally {
                        teardownSocket()
                    }
                }

                delay(50)
                sendPing()

                try {
                    withTimeout(HANDSHAKE_TIMEOUT_MS) {
                        handshake.await()
                    }
                    Log.d(TAG, "CLIENT: handshake OK via $label")
                    _lastError.value = null
                    startHeartbeat(device)
                    if (connectHfpEnabled) {
                        connectHfpProfile(device)
                    }
                    return true
                } catch (e: Exception) {
                    Log.w(TAG, "CLIENT: handshake failed via $label: ${e.message}")
                    readJob?.cancel()
                    teardownSocket()
                }
            } catch (e: Exception) {
                Log.e(TAG, "CLIENT: $label failed: ${e.message}")
            }
        }

        _lastError.value = "Could not reach watch — open Sidelink on the watch and try Connect"
        return false
    }

    // ── HFP (best effort, never affects the RFCOMM channel) ───────────────────

    /**
     * Attempts to bring up the Hands-Free Profile (HFP) connection to the watch using the
     * hidden BluetoothHeadset#connect(BluetoothDevice) method via reflection, since it is not
     * part of the public SDK. This only makes the watch appear "connected" for calls in its
     * system Bluetooth UI; Sidelink itself does not route call audio.
     *
     * Best-effort only: failures are logged and swallowed so they never affect the RFCOMM
     * notification channel, which is the app's core function.
     */
    private fun connectHfpProfile(device: BluetoothDevice) {
        try {
            bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    if (profile != BluetoothProfile.HEADSET) return
                    hfpProxy = proxy as? BluetoothHeadset
                    try {
                        val connectMethod = BluetoothHeadset::class.java.getMethod("connect", BluetoothDevice::class.java)
                        connectMethod.invoke(hfpProxy, device)
                        Log.d(TAG, "CLIENT: HFP connect requested")
                    } catch (e: Exception) {
                        Log.w(TAG, "CLIENT: HFP connect failed: ${e.message}")
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    hfpProxy = null
                }
            }, BluetoothProfile.HEADSET)
        } catch (e: Exception) {
            Log.w(TAG, "CLIENT: HFP proxy setup failed: ${e.message}")
        }
    }

    private fun disconnectHfpProfile(device: BluetoothDevice?) {
        val proxy = hfpProxy ?: return
        try {
            if (device != null) {
                val disconnectMethod = BluetoothHeadset::class.java.getMethod("disconnect", BluetoothDevice::class.java)
                disconnectMethod.invoke(proxy, device)
            }
        } catch (e: Exception) {
            Log.w(TAG, "CLIENT: HFP disconnect failed: ${e.message}")
        } finally {
            try {
                bluetoothAdapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
            } catch (_: Exception) {
            }
            hfpProxy = null
        }
    }

    /**
     * Returns true if the watch is currently connected on the HFP profile, false otherwise.
     * Uses the public BluetoothProfile#getConnectionState(BluetoothDevice) API on whatever
     * proxy we currently hold; if we don't hold a proxy yet, treats it as disconnected so the
     * watchdog will attempt to (re)connect.
     */
    private fun isHfpConnected(device: BluetoothDevice): Boolean {
        val proxy = hfpProxy ?: return false
        return try {
            proxy.getConnectionState(device) == BluetoothProfile.STATE_CONNECTED
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Periodically checked from the heartbeat loop while RFCOMM stays connected. HFP can drop
     * independently of our RFCOMM socket (watch sleep, OS profile teardown, etc.), and nothing
     * else will bring it back up since Sidelink is the one that originally requested it.
     */
    private fun maintainHfpConnection(device: BluetoothDevice) {
        if (!connectHfpEnabled) return
        if (hfpProxy != null && isHfpConnected(device)) return
        Log.d(TAG, "CLIENT: HFP not connected, retrying")
        connectHfpProfile(device)
    }

    // ── Keep-alive and incoming lines ─────────────────────────────────────────

    private fun startHeartbeat(device: BluetoothDevice) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            delay(5_000)
            while (isActive && _state.value == TransportState.CONNECTED) {
                val handshake = CompletableDeferred<Unit>()
                pongDeferred = handshake
                sendPing()
                try {
                    withTimeout(HANDSHAKE_TIMEOUT_MS) {
                        handshake.await()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "CLIENT: keep-alive timeout, closing connection")
                    teardownSocket()
                    break
                }
                maintainHfpConnection(device)
                val intervalMs = keepAliveIntervalSec.coerceIn(15, 120) * 1000L
                delay(intervalMs)
            }
        }
    }

    /**
     * Runs on the reader thread so a PONG can never lose a race against the keep-alive timeout.
     * Keep-alive traffic is consumed here; everything else goes up to [onMessage].
     */
    private fun dispatchIncomingLine(line: String) {
        val type = try {
            JSONObject(line).optString(CommunicationConstants.KEY_TYPE)
        } catch (e: Exception) {
            Log.e(TAG, "CLIENT: line parse error: ${e.message}")
            return
        }
        when (type) {
            CommunicationConstants.TYPE_PONG -> pongDeferred?.complete(Unit)
            CommunicationConstants.TYPE_PING -> sendPong()
            else -> onMessage?.invoke(line)
        }
    }

    private fun sendPing() = send(JSONObject().apply { put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_PING) }.toString())
    private fun sendPong() = send(JSONObject().apply { put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_PONG) }.toString())

    private fun teardownSocket() {
        heartbeatJob?.cancel()
        readJob?.cancel()
        readJob = null
        if (connectHfpEnabled) {
            val deviceForHfp = clientSocket?.remoteDevice
            disconnectHfpProfile(deviceForHfp)
        }
        try {
            clientSocket?.close()
        } catch (_: Exception) {
        }
        clientSocket = null
        writer = null
        reader = null
        if (_state.value == TransportState.CONNECTED) {
            _state.value = TransportState.DISCONNECTED
        }
    }

    private companion object {
        const val TAG = "SidelinkPhoneBT"
        const val CONNECT_TIMEOUT_MS = 8_000L
        const val HANDSHAKE_TIMEOUT_MS = 6_000L
    }
}
