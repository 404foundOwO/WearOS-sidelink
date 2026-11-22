package com.found404.sidelink.probe

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.found404.sidelink.shared.BleConstants
import com.found404.sidelink.shared.BleProbeProtocol
import com.found404.sidelink.shared.FrameReassembler
import com.found404.sidelink.shared.LengthPrefixedFramer

/**
 * Throw-away GATT central: finds the watch by service UUID, connects, negotiates MTU, then
 * uploads N bytes (framed + chunked, write-without-response) and downloads N bytes (notify),
 * logging timings under the tag BleProbe. Debug builds only; driven by adb (see ProbeReceiver).
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
object BleProbeClient {
    private const val TAG = "BleProbe"
    private const val SCAN_TIMEOUT_MS = 20_000L

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var appContext: Context

    private var gatt: BluetoothGatt? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var scanCallback: ScanCallback? = null
    private var scanner: android.bluetooth.le.BluetoothLeScanner? = null

    private var mtu = 23
    private var ready = false
    private var testSize = 20_000
    private var phase = Phase.IDLE
    private var t0 = 0L
    private var scanStartedAt = 0L
    private var connectStartedAt = 0L

    private val reassembler = FrameReassembler()
    private val lock = Any()
    private val writeQueue = ArrayDeque<ByteArray>()
    private var writeInFlight = false

    // Diagnostics
    private var useResponse = false
    private var chunksIssued = 0
    private var chunksCompleted = 0
    private var chunksQueuedTotal = 0
    private val progressTick = object : Runnable {
        override fun run() {
            if (phase == Phase.IDLE) return
            Log.i(TAG, "CLIENT: progress phase=$phase issued=$chunksIssued completed=$chunksCompleted " +
                "queuedTotal=$chunksQueuedTotal inFlight=$writeInFlight")
            handler.postDelayed(this, 2000)
        }
    }

    private enum class Phase { IDLE, UPLOAD, DOWNLOAD }

    fun start(context: Context, size: Int, withResponse: Boolean) {
        appContext = context.applicationContext
        testSize = size
        useResponse = withResponse
        if (ready) {
            Log.i(TAG, "CLIENT: already connected, running test size=$size")
            runTest()
            return
        }
        val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.e(TAG, "CLIENT: Bluetooth unavailable or off")
            return
        }
        stopScan()
        val sc = adapter.bluetoothLeScanner
        if (sc == null) {
            Log.e(TAG, "CLIENT: no BluetoothLeScanner")
            return
        }
        scanner = sc
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val found = SystemClock.elapsedRealtime() - scanStartedAt
                Log.i(TAG, "CLIENT: found watch ${result.device.address} rssi=${result.rssi} after ${found}ms")
                stopScan()
                connect(result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e(TAG, "CLIENT: scan failed code=$errorCode")
            }
        }
        scanCallback = cb
        scanStartedAt = SystemClock.elapsedRealtime()
        try {
            sc.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                cb
            )
            Log.i(TAG, "CLIENT: scanning for service ${BleConstants.SERVICE_UUID}...")
        } catch (e: Exception) {
            Log.e(TAG, "CLIENT: startScan threw", e)
            return
        }
        handler.postDelayed({
            if (scanCallback === cb) {
                Log.e(TAG, "CLIENT: scan timeout, watch not found (is the watch advertising?)")
                stopScan()
            }
        }, SCAN_TIMEOUT_MS)
    }

    fun stop() {
        stopScan()
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        ready = false
        Log.i(TAG, "CLIENT: stopped")
    }

    private fun stopScan() {
        try {
            scanCallback?.let { scanner?.stopScan(it) }
        } catch (_: Exception) {
        }
        scanCallback = null
    }

    private fun connect(device: BluetoothDevice) {
        connectStartedAt = SystemClock.elapsedRealtime()
        gatt = device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                val ms = SystemClock.elapsedRealtime() - connectStartedAt
                Log.i(TAG, "CLIENT: connected status=$status in ${ms}ms, requesting high priority + MTU ${BleConstants.REQUESTED_MTU}")
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                g.requestMtu(BleConstants.REQUESTED_MTU)
            } else {
                Log.i(TAG, "CLIENT: disconnected status=$status")
                ready = false
                rx = null
                reassembler.reset()
                synchronized(lock) {
                    writeQueue.clear()
                    writeInFlight = false
                }
                g.close()
                if (gatt === g) gatt = null
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            mtu = newMtu
            Log.i(TAG, "CLIENT: MTU=$newMtu status=$status (payload ${newMtu - BleConstants.ATT_OVERHEAD} bytes/packet)")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            val service = g.getService(BleConstants.SERVICE_UUID)
            if (status != BluetoothGatt.GATT_SUCCESS || service == null) {
                Log.e(TAG, "CLIENT: service discovery failed status=$status service=${service != null}")
                return
            }
            rx = service.getCharacteristic(BleConstants.RX_CHAR_UUID)
            val tx = service.getCharacteristic(BleConstants.TX_CHAR_UUID)
            if (rx == null || tx == null) {
                Log.e(TAG, "CLIENT: characteristics missing rx=${rx != null} tx=${tx != null}")
                return
            }
            g.setCharacteristicNotification(tx, true)
            val cccd = tx.getDescriptor(BleConstants.CCCD_UUID)
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            Log.i(TAG, "CLIENT: services OK, subscribing -> ${g.writeDescriptor(cccd)}")
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            Log.i(TAG, "CLIENT: subscribe status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                ready = true
                runTest()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            chunksCompleted++
            if (chunksCompleted <= 3) Log.i(TAG, "CLIENT: onCharacteristicWrite #$chunksCompleted status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "CLIENT: write status=$status")
            synchronized(lock) { writeInFlight = false }
            pumpWrite()
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val value = c.value ?: return
            val messages = try {
                reassembler.feed(value)
            } catch (e: Exception) {
                Log.e(TAG, "CLIENT: corrupt stream: ${e.message}")
                return
            }
            for (m in messages) handleMessage(m)
        }
    }

    private fun runTest() {
        if (phase != Phase.IDLE) {
            Log.w(TAG, "CLIENT: test already running, ignoring")
            return
        }
        phase = Phase.UPLOAD
        chunksIssued = 0
        chunksCompleted = 0
        chunksQueuedTotal = 0
        t0 = SystemClock.elapsedRealtime()
        handler.postDelayed(progressTick, 2000)
        Log.i(TAG, "CLIENT: UPLOAD start size=$testSize chunk=${BleConstants.chunkSize(mtu)} " +
            "writeType=${if (useResponse) "WITH_RESPONSE" else "NO_RESPONSE"}")
        sendMessage(BleProbeProtocol.data(testSize))
    }

    private fun handleMessage(msg: ByteArray) {
        val elapsed = SystemClock.elapsedRealtime() - t0
        when (msg.firstOrNull()) {
            BleProbeProtocol.T_ACK -> {
                Log.i(TAG, "CLIENT: UPLOAD done ok=${BleProbeProtocol.ackOk(msg)} " +
                    "len=${BleProbeProtocol.ackLen(msg)} in ${elapsed}ms (${kbps(testSize, elapsed)} kbit/s)")
                phase = Phase.DOWNLOAD
                t0 = SystemClock.elapsedRealtime()
                Log.i(TAG, "CLIENT: DOWNLOAD start size=$testSize")
                sendMessage(BleProbeProtocol.request(testSize))
            }
            BleProbeProtocol.T_DATA -> {
                val ok = BleProbeProtocol.verifyData(msg)
                Log.i(TAG, "CLIENT: DOWNLOAD done ok=$ok size=${msg.size - 1} in ${elapsed}ms (${kbps(msg.size - 1, elapsed)} kbit/s)")
                phase = Phase.IDLE
                Log.i(TAG, "CLIENT: PROBE DONE")
            }
            else -> Log.w(TAG, "CLIENT: unknown message type ${msg.firstOrNull()}")
        }
    }

    private fun kbps(bytes: Int, ms: Long): Long = if (ms <= 0) 0 else bytes * 8L / ms

    private fun sendMessage(msg: ByteArray) {
        val chunks = LengthPrefixedFramer.chunk(
            LengthPrefixedFramer.encode(msg),
            BleConstants.chunkSize(mtu)
        )
        chunksQueuedTotal += chunks.size
        synchronized(lock) { writeQueue.addAll(chunks) }
        pumpWrite()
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
        characteristic.writeType = if (useResponse) BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        characteristic.value = chunk
        chunksIssued++
        if (chunksIssued <= 3) Log.i(TAG, "CLIENT: issuing write #$chunksIssued (${chunk.size} bytes)")
        if (!g.writeCharacteristic(characteristic)) {
            chunksIssued--
            // Stack busy: put the chunk back and retry shortly.
            synchronized(lock) {
                writeQueue.addFirst(chunk)
                writeInFlight = false
            }
            handler.postDelayed({ pumpWrite() }, 5)
        }
    }
}
