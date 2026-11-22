package com.found404.sidelink.communication

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.util.Log
import com.found404.sidelink.shared.CommunicationConstants
import com.found404.sidelink.shared.Transport
import com.found404.sidelink.shared.TransportState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter

/**
 * Watch-side RFCOMM transport: listens for the phone, serves one client at a time and
 * answers keep-alive pings. Messages are newline-delimited JSON.
 */
class RfcommServerTransport(private val context: Context) : Transport {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter

    // Dedicated scope that survives service restarts (lives as long as the process)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var serverJob: Job? = null
    @Volatile private var watchdogJob: Job? = null
    @Volatile private var serverSocket: BluetoothServerSocket? = null
    @Volatile private var clientSocket: BluetoothSocket? = null
    @Volatile private var writer: PrintWriter? = null
    @Volatile private var reader: BufferedReader? = null

    private val _state = MutableStateFlow(TransportState.DISCONNECTED)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile override var onMessage: ((String) -> Unit)? = null

    // ── Transport ─────────────────────────────────────────────────────────────

    /**
     * Safe to call multiple times — always cancels any previous server job
     * and starts fresh. This fixes the "needs multiple restarts" bug where
     * the singleton's serverJob was still running (or stuck) from a previous
     * service instance.
     */
    override fun start() {
        Log.d(TAG, "SERVER: start — cancelling any previous job")
        serverJob?.cancel()
        closeServerSocket()
        closeClientSocket()

        serverJob = scope.launch {
            acceptLoop()
        }
    }

    override fun stop() {
        Log.d(TAG, "SERVER: stop()")
        serverJob?.cancel()
        serverJob = null
        closeServerSocket()
        closeClientSocket()
    }

    override fun send(message: String) {
        val w = writer ?: return
        scope.launch(Dispatchers.IO) {
            try {
                synchronized(w) { w.println(message) }
            } catch (e: Exception) {
                Log.e(TAG, "SERVER: send failed: ${e.message}")
                closeClientSocket()
            }
        }
    }

    // ── Accept loop ───────────────────────────────────────────────────────────

    private suspend fun acceptLoop() = coroutineScope {
        while (isActive) {
            if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled) {
                _state.value = TransportState.DISCONNECTED
                _lastError.value = "Bluetooth disabled"
                delay(5000)
                continue
            }

            try {
                if (serverSocket == null) {
                    openServerSocket()
                }

                if (serverSocket == null) {
                    Log.e(TAG, "SERVER: Could not open server socket, retrying in 3s")
                    delay(3000)
                    continue
                }

                _state.value = TransportState.CONNECTING
                Log.d(TAG, "SERVER: waiting for accept()...")

                val socket = withContext(Dispatchers.IO) {
                    serverSocket?.accept()
                }

                if (socket != null) {
                    Log.d(TAG, "SERVER: connection accepted from ${socket.remoteDevice?.address}")
                    serveClient(socket) // Strictly sequential handling
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Log.e(TAG, "SERVER: loop error: ${e.message}")
                closeServerSocket()
                _state.value = TransportState.DISCONNECTED
                delay(2000)
            }
        }
    }

    private fun openServerSocket() {
        try {
            // Priority: Insecure RFCOMM on Channel 1 (Most compatible with Galaxy Watch & Wear OS)
            val m = bluetoothAdapter!!.javaClass.getMethod("listenUsingRfcommOn", Int::class.java)
            serverSocket = m.invoke(bluetoothAdapter, 1) as BluetoothServerSocket
            Log.d(TAG, "SERVER: socket opened via reflection (ch 1)")
        } catch (e: Exception) {
            Log.w(TAG, "SERVER: reflection failed, trying insecure UUID")
            try {
                serverSocket = bluetoothAdapter!!.listenUsingInsecureRfcommWithServiceRecord(
                    CommunicationConstants.DEFAULT_BLUETOOTH_NAME,
                    CommunicationConstants.UUID_NOTIF_MIRROR
                )
                Log.d(TAG, "SERVER: socket opened via insecure UUID")
            } catch (e2: Exception) {
                Log.e(TAG, "SERVER: all socket open methods failed: ${e2.message}")
            }
        }
    }

    // ── Client session ────────────────────────────────────────────────────────

    private suspend fun serveClient(socket: BluetoothSocket) {
        clientSocket = socket
        try {
            writer = PrintWriter(BufferedWriter(OutputStreamWriter(socket.outputStream)), true)
            reader = BufferedReader(InputStreamReader(socket.inputStream))

            _state.value = TransportState.CONNECTED
            _lastError.value = null
            Log.d(TAG, "SERVER: client session started")

            sendPong() // Immediate handshake response
            startWatchdog()

            withContext(Dispatchers.IO) {
                while (isActive && _state.value == TransportState.CONNECTED) {
                    val line = reader?.readLine() ?: break
                    resetWatchdog()
                    if (line.isNotBlank()) dispatchIncomingLine(line)
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "SERVER: session error: ${e.message}")
        } finally {
            Log.d(TAG, "SERVER: cleaning up session")
            _state.value = TransportState.DISCONNECTED
            closeClientSocket()
        }
    }

    /** Keep-alive traffic is answered here; everything else goes up to [onMessage]. */
    private fun dispatchIncomingLine(line: String) {
        val type = try {
            JSONObject(line).optString(CommunicationConstants.KEY_TYPE)
        } catch (e: Exception) {
            Log.e(TAG, "SERVER: line parse error: ${e.message}")
            return
        }
        when (type) {
            CommunicationConstants.TYPE_PING -> sendPong()
            CommunicationConstants.TYPE_PONG -> Unit
            else -> onMessage?.invoke(line)
        }
    }

    private fun sendPong() = send(JSONObject().apply {
        put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_PONG)
    }.toString())

    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            while (isActive && _state.value == TransportState.CONNECTED) {
                delay(READ_TIMEOUT_MS)
                Log.w(TAG, "SERVER: Watchdog timeout - no data from phone. Closing.")
                closeClientSocket()
            }
        }
    }

    private fun resetWatchdog() {
        startWatchdog()
    }

    // ── Socket close helpers ──────────────────────────────────────────────────

    private fun closeServerSocket() {
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun closeClientSocket() {
        _state.value = TransportState.DISCONNECTED
        watchdogJob?.cancel()
        try { clientSocket?.close() } catch (_: Exception) {}
        clientSocket = null
        writer = null
        reader = null
    }

    private companion object {
        const val TAG = "SidelinkWearBT"
        const val READ_TIMEOUT_MS = 120_000L // 2× default keep-alive window
    }
}
