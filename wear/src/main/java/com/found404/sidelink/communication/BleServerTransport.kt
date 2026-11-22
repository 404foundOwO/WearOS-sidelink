package com.found404.sidelink.communication

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import com.found404.sidelink.shared.BleConstants
import com.found404.sidelink.shared.CommunicationConstants
import com.found404.sidelink.shared.FrameReassembler
import com.found404.sidelink.shared.LengthPrefixedFramer
import com.found404.sidelink.shared.Transport
import com.found404.sidelink.shared.TransportState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * Watch-side BLE GATT transport (peripheral). Hosts the Sidelink GATT service, advertises its UUID
 * while no phone is connected, and serves one bonded phone at a time.
 *
 * Must live inside the foreground service: Wear OS freezes cached background apps, which silently
 * stops GATT callbacks.
 *
 * Security: the characteristics require an encrypted link (see [BleConstants.REQUIRE_ENCRYPTION])
 * and connections from devices that are not bonded are dropped.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BleServerTransport(context: Context) : Transport {
    private val appContext = context.applicationContext
    private val btManager = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    private val _state = MutableStateFlow(TransportState.DISCONNECTED)
    override val state: StateFlow<TransportState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    override val lastError: StateFlow<String?> = _lastError.asStateFlow()

    @Volatile override var onMessage: ((String) -> Unit)? = null

    @Volatile private var wanted = false
    private var server: BluetoothGattServer? = null
    private var tx: BluetoothGattCharacteristic? = null
    @Volatile private var device: BluetoothDevice? = null
    @Volatile private var advertising = false
    @Volatile private var subscribed = false
    @Volatile private var mtu = 23
    private val reassembler = FrameReassembler()

    private val lock = Any()
    private val notifyQueue = ArrayDeque<ByteArray>()
    private var notifyInFlight = false
    private var busyRetries = 0

    private val handler = Handler(Looper.getMainLooper())
    private var subscribeDeadline: Runnable? = null

    private var receiverRegistered = false
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> if (wanted) {
                    Log.d(TAG, "Bluetooth turned ON, reopening GATT server")
                    openServer()
                }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    closeServer()
                    _lastError.value = "Bluetooth disabled"
                }
            }
        }
    }

    // ── Transport ─────────────────────────────────────────────────────────────

    /** Safe to call repeatedly: always reopens the server from scratch. */
    override fun start() {
        wanted = true
        if (!receiverRegistered) {
            appContext.registerReceiver(bluetoothStateReceiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED))
            receiverRegistered = true
        }
        openServer()
    }

    override fun stop() {
        wanted = false
        if (receiverRegistered) {
            try { appContext.unregisterReceiver(bluetoothStateReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
        closeServer()
    }

    override fun send(message: String) {
        if (!subscribed || device == null) return
        val encoded = LengthPrefixedFramer.encode(message.toByteArray(Charsets.UTF_8))
        val chunks = LengthPrefixedFramer.chunk(encoded, BleConstants.chunkSize(mtu))
        // addAll under the lock keeps whole messages together: frames never interleave.
        synchronized(lock) { notifyQueue.addAll(chunks) }
        pumpNotify()
    }

    // ── Server lifecycle ──────────────────────────────────────────────────────

    @Synchronized
    private fun openServer() {
        closeServer()
        val adapter = btManager.adapter
        if (adapter == null || !adapter.isEnabled) {
            _lastError.value = "Bluetooth disabled"
            _state.value = TransportState.DISCONNECTED
            return
        }
        try {
            val srv = btManager.openGattServer(appContext, callback)
            if (srv == null) {
                _lastError.value = "Could not open the Bluetooth LE server"
                return
            }
            server = srv

            val enc = BleConstants.REQUIRE_ENCRYPTION
            val service = BluetoothGattService(BleConstants.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val rx = BluetoothGattCharacteristic(
                BleConstants.RX_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                if (enc) BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED else BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val txChar = BluetoothGattCharacteristic(
                BleConstants.TX_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                if (enc) BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED else BluetoothGattCharacteristic.PERMISSION_READ
            )
            txChar.addDescriptor(
                BluetoothGattDescriptor(
                    BleConstants.CCCD_UUID,
                    if (enc) {
                        BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
                    } else {
                        BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                    }
                )
            )
            service.addCharacteristic(rx)
            service.addCharacteristic(txChar)
            tx = txChar
            if (!srv.addService(service)) {
                _lastError.value = "Could not register the Bluetooth LE service"
            }
        } catch (e: Exception) {
            Log.e(TAG, "openServer failed", e)
            _lastError.value = "Bluetooth LE error: ${e.message}"
        }
    }

    @Synchronized
    private fun closeServer() {
        try { btManager.adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) } catch (_: Exception) {}
        advertising = false
        try { server?.close() } catch (_: Exception) {}
        server = null
        tx = null
        resetLink()
        _state.value = TransportState.DISCONNECTED
    }

    /** Forget the connected phone. The server itself stays up. */
    private fun resetLink() {
        cancelSubscribeDeadline()
        device = null
        subscribed = false
        mtu = 23
        reassembler.reset()
        synchronized(lock) {
            notifyQueue.clear()
            notifyInFlight = false
            busyRetries = 0
        }
    }

    /**
     * A phone that connects must subscribe promptly. If it does not, the link is a leftover (for
     * example the phone connected to a previous incarnation of this server that crashed, and the
     * Bluetooth stack kept the link up). Dropping it makes the phone reconnect and set up afresh.
     */
    private fun armSubscribeDeadline(dev: BluetoothDevice) {
        cancelSubscribeDeadline()
        val r = Runnable {
            if (device?.address == dev.address && !subscribed) {
                Log.w(TAG, "phone did not subscribe within ${SUBSCRIBE_DEADLINE_MS} ms, dropping stale link")
                server?.cancelConnection(dev)
            }
        }
        subscribeDeadline = r
        handler.postDelayed(r, SUBSCRIBE_DEADLINE_MS)
    }

    private fun cancelSubscribeDeadline() {
        subscribeDeadline?.let { handler.removeCallbacks(it) }
        subscribeDeadline = null
    }

    private fun startAdvertising() {
        if (!wanted || server == null || advertising) return
        val advertiser = btManager.adapter?.bluetoothLeAdvertiser
        if (advertiser == null) {
            _lastError.value = "This watch cannot advertise over Bluetooth LE"
            return
        }
        val settings = AdvertiseSettings.Builder()
            // Balanced (~250 ms) instead of low-latency: the phone reconnects within a second or two,
            // and this keeps running for as long as the watch waits.
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        // Only the service UUID: no device name or personal data in the advertisement.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID))
            .build()
        try {
            advertiser.startAdvertising(settings, data, advertiseCallback)
        } catch (e: Exception) {
            Log.e(TAG, "startAdvertising threw", e)
            _lastError.value = "Bluetooth LE advertising failed"
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            Log.d(TAG, "advertising")
            if (_state.value != TransportState.CONNECTED) _state.value = TransportState.CONNECTING
        }

        override fun onStartFailure(errorCode: Int) {
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                advertising = true
                return
            }
            advertising = false
            Log.e(TAG, "advertising failed code=$errorCode")
            _lastError.value = "Bluetooth LE advertising failed (code $errorCode)"
        }
    }

    // ── GATT server callbacks ─────────────────────────────────────────────────

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            Log.d(TAG, "service added status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising()
            else _lastError.value = "Could not register the Bluetooth LE service (status $status)"
        }

        override fun onConnectionStateChange(dev: BluetoothDevice, status: Int, newState: Int) {
            Log.d(TAG, "connection ${dev.address} status=$status newState=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                // Only the bonded phone may use the stream.
                if (dev.bondState != BluetoothDevice.BOND_BONDED) {
                    Log.w(TAG, "rejecting unbonded device ${dev.address}")
                    server?.cancelConnection(dev)
                    return
                }
                // One phone at a time.
                if (device != null && device?.address != dev.address) {
                    server?.cancelConnection(dev)
                    return
                }
                device = dev
                advertising = false // advertising stops while connected
                armSubscribeDeadline(dev)
            } else if (device == null || device?.address == dev.address) {
                resetLink()
                _state.value = if (server != null) TransportState.CONNECTING else TransportState.DISCONNECTED
                startAdvertising()
            }
        }

        override fun onMtuChanged(dev: BluetoothDevice, newMtu: Int) {
            mtu = newMtu
            Log.d(TAG, "MTU=$newMtu")
        }

        override fun onDescriptorWriteRequest(
            dev: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            if (responseNeeded) {
                server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            if (descriptor.uuid == BleConstants.CCCD_UUID && dev.address == device?.address) {
                subscribed = value.isNotEmpty() && value[0].toInt() != 0
                if (subscribed) cancelSubscribeDeadline()
                Log.d(TAG, "phone ${if (subscribed) "subscribed" else "unsubscribed"}")
                _lastError.value = null
                _state.value = if (subscribed) TransportState.CONNECTED else TransportState.CONNECTING
            }
        }

        override fun onCharacteristicWriteRequest(
            dev: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            if (responseNeeded) {
                server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            if (characteristic.uuid != BleConstants.RX_CHAR_UUID || dev.address != device?.address) return
            if (!subscribed) {
                // Data without a subscription: the phone thinks an old session is still alive.
                Log.w(TAG, "write from an unsubscribed phone, dropping stale link")
                server?.cancelConnection(dev)
                return
            }
            val messages = try {
                reassembler.feed(value)
            } catch (e: Exception) {
                Log.e(TAG, "corrupt stream: ${e.message}, dropping phone")
                server?.cancelConnection(dev)
                return
            }
            for (m in messages) dispatch(String(m, Charsets.UTF_8))
        }

        override fun onNotificationSent(dev: BluetoothDevice, status: Int) {
            synchronized(lock) { notifyInFlight = false }
            if (status != BluetoothGatt.GATT_SUCCESS) Log.w(TAG, "notify status=$status")
            pumpNotify()
        }
    }

    /** Keep-alive traffic is answered here; everything else goes up to [onMessage]. */
    private fun dispatch(text: String) {
        if (text.length <= SHORT_MESSAGE_MAX) {
            val type = try { JSONObject(text).optString(CommunicationConstants.KEY_TYPE) } catch (_: Exception) { "" }
            when (type) {
                CommunicationConstants.TYPE_PING -> {
                    send(JSONObject().put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_PONG).toString())
                    return
                }
                CommunicationConstants.TYPE_PONG -> return
            }
        }
        onMessage?.invoke(text)
    }

    /** One notification in flight at a time; the next goes out from onNotificationSent. */
    private fun pumpNotify() {
        val dev = device ?: return
        val txChar = tx ?: return
        val srv = server ?: return
        val chunk = synchronized(lock) {
            if (notifyInFlight || notifyQueue.isEmpty()) return
            notifyInFlight = true
            notifyQueue.removeFirst()
        }
        txChar.value = chunk
        val queued = try {
            srv.notifyCharacteristicChanged(dev, txChar, false)
        } catch (e: Exception) {
            Log.e(TAG, "notify threw", e)
            false
        }
        if (queued) {
            busyRetries = 0
        } else {
            val giveUp = synchronized(lock) {
                notifyQueue.addFirst(chunk)
                notifyInFlight = false
                ++busyRetries > MAX_BUSY_RETRIES
            }
            if (giveUp) {
                Log.e(TAG, "stack stuck busy, dropping phone")
                srv.cancelConnection(dev)
            } else {
                Thread { Thread.sleep(5); pumpNotify() }.start()
            }
        }
    }

    private companion object {
        const val TAG = "SidelinkWearBLE"
        const val MAX_BUSY_RETRIES = 400 // ~2 s of 5 ms retries
        const val SUBSCRIBE_DEADLINE_MS = 10_000L
        const val SHORT_MESSAGE_MAX = 64 // ping/pong are ~15 chars; real messages are longer or parsed later
    }
}
