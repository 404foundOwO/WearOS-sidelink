package com.found404.sidelink.probe

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import android.os.SystemClock
import android.util.Log
import com.found404.sidelink.shared.BleConstants
import com.found404.sidelink.shared.BleProbeProtocol
import com.found404.sidelink.shared.FrameReassembler
import com.found404.sidelink.shared.LengthPrefixedFramer

/**
 * Throw-away GATT peripheral for measuring what the watch can do: does it advertise, what MTU
 * does the phone get, how fast can framed messages move in each direction.
 * Debug builds only; driven by adb broadcasts (see ProbeReceiver).
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
object BleProbeServer {
    private const val TAG = "BleProbe"

    private var server: BluetoothGattServer? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var device: BluetoothDevice? = null
    private var adapterRef: android.bluetooth.BluetoothAdapter? = null
    private var advertising = false

    private var mtu = 23
    private val reassembler = FrameReassembler()
    private var firstChunkAt = 0L

    private val lock = Any()
    private val notifyQueue = ArrayDeque<ByteArray>()
    private var notifyInFlight = false
    private var subscribed = false

    private var appContext: Context? = null
    private var writeRequests = 0
    private var notifySent = 0

    /** Samsung watches hide third-party app logs, so mirror everything to a file readable via run-as. */
    private fun plog(level: String, msg: String) {
        when (level) {
            "E" -> Log.e(TAG, msg)
            "W" -> Log.w(TAG, msg)
            else -> Log.i(TAG, msg)
        }
        try {
            val dir = appContext?.filesDir ?: return
            java.io.File(dir, "probe.log").appendText(
                "${java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())} $level $msg\n"
            )
        } catch (_: Exception) {
        }
    }

    fun start(context: Context) {
        appContext = context.applicationContext
        val manager = context.applicationContext.getSystemService(BluetoothManager::class.java)
        val adapter = manager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            plog("E", "SERVER: Bluetooth unavailable or off")
            return
        }
        adapterRef = adapter
        plog("I", "SERVER: multipleAdvertisement=${adapter.isMultipleAdvertisementSupported} " +
            "le2M=${adapter.isLe2MPhySupported} leExtAdv=${adapter.isLeExtendedAdvertisingSupported} " +
            "name=${adapter.name}")
        if (server != null) {
            plog("I", "SERVER: already running, re-advertising")
            startAdvertising()
            return
        }
        try {
            val srv = manager.openGattServer(context.applicationContext, callback)
            if (srv == null) {
                plog("E", "SERVER: openGattServer returned null")
                return
            }
            server = srv

            val service = BluetoothGattService(BleConstants.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val rx = BluetoothGattCharacteristic(
                BleConstants.RX_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val txChar = BluetoothGattCharacteristic(
                BleConstants.TX_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ
            )
            txChar.addDescriptor(
                BluetoothGattDescriptor(
                    BleConstants.CCCD_UUID,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
                )
            )
            service.addCharacteristic(rx)
            service.addCharacteristic(txChar)
            tx = txChar
            plog("I", "SERVER: addService -> ${srv.addService(service)}")
        } catch (e: Exception) {
            plog("E", "SERVER: start failed" + " " + e)
        }
    }

    fun stop() {
        try {
            adapterRef?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
        } catch (_: Exception) {
        }
        advertising = false
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
        tx = null
        device = null
        synchronized(lock) {
            notifyQueue.clear()
            notifyInFlight = false
        }
        plog("I", "SERVER: stopped")
    }

    private fun startAdvertising() {
        val advertiser = adapterRef?.bluetoothLeAdvertiser
        if (advertiser == null) {
            plog("E", "SERVER: no BluetoothLeAdvertiser, peripheral mode unsupported on this device")
            return
        }
        if (advertising) return
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(BleConstants.SERVICE_UUID))
            .build()
        try {
            advertiser.startAdvertising(settings, data, advertiseCallback)
        } catch (e: Exception) {
            plog("E", "SERVER: startAdvertising threw" + " " + e)
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertising = true
            plog("I", "SERVER: advertising started OK (${settingsInEffect})")
        }

        override fun onStartFailure(errorCode: Int) {
            advertising = false
            val reason = when (errorCode) {
                ADVERTISE_FAILED_DATA_TOO_LARGE -> "DATA_TOO_LARGE"
                ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "TOO_MANY_ADVERTISERS"
                ADVERTISE_FAILED_ALREADY_STARTED -> "ALREADY_STARTED"
                ADVERTISE_FAILED_INTERNAL_ERROR -> "INTERNAL_ERROR"
                ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "FEATURE_UNSUPPORTED"
                else -> "unknown"
            }
            plog("E", "SERVER: advertising FAILED code=$errorCode ($reason)")
        }
    }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            plog("I", "SERVER: service added status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) startAdvertising()
        }

        override fun onConnectionStateChange(dev: BluetoothDevice, status: Int, newState: Int) {
            plog("I", "SERVER: connection ${dev.address} status=$status newState=$newState")
            if (newState == android.bluetooth.BluetoothProfile.STATE_CONNECTED) {
                device = dev
                advertising = false // advertising stops while connected
            } else {
                device = null
                subscribed = false
                mtu = 23
                reassembler.reset()
                synchronized(lock) {
                    notifyQueue.clear()
                    notifyInFlight = false
                }
                startAdvertising()
            }
        }

        override fun onMtuChanged(dev: BluetoothDevice, newMtu: Int) {
            mtu = newMtu
            plog("I", "SERVER: MTU=$newMtu (payload ${newMtu - BleConstants.ATT_OVERHEAD} bytes/packet)")
        }

        override fun onDescriptorWriteRequest(
            dev: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            if (descriptor.uuid == BleConstants.CCCD_UUID) {
                subscribed = value.isNotEmpty() && value[0].toInt() != 0
                plog("I", "SERVER: phone ${if (subscribed) "subscribed to" else "unsubscribed from"} notifications")
            }
            if (responseNeeded) {
                server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
        }

        override fun onCharacteristicWriteRequest(
            dev: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray
        ) {
            if (responseNeeded) {
                server?.sendResponse(dev, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            writeRequests++
            if (writeRequests <= 3) plog("I", "SERVER: write request #$writeRequests len=${value.size} responseNeeded=$responseNeeded uuid=${characteristic.uuid}")
            if (characteristic.uuid != BleConstants.RX_CHAR_UUID) return
            if (firstChunkAt == 0L) firstChunkAt = SystemClock.elapsedRealtime()
            val messages = try {
                reassembler.feed(value)
            } catch (e: Exception) {
                plog("E", "SERVER: corrupt stream: ${e.message}")
                return
            }
            for (m in messages) handleMessage(m)
        }

        override fun onNotificationSent(dev: BluetoothDevice, status: Int) {
            synchronized(lock) { notifyInFlight = false }
            notifySent++
            if (notifySent <= 3) plog("I", "SERVER: onNotificationSent #$notifySent status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) plog("W", "SERVER: notify status=$status")
            pumpNotify()
        }
    }

    private fun handleMessage(msg: ByteArray) {
        val elapsed = SystemClock.elapsedRealtime() - firstChunkAt
        firstChunkAt = 0L
        when (msg.firstOrNull()) {
            BleProbeProtocol.T_DATA -> {
                val ok = BleProbeProtocol.verifyData(msg)
                val size = msg.size - 1
                plog("I", "SERVER: received DATA size=$size ok=$ok in ${elapsed}ms")
                sendMessage(BleProbeProtocol.ack(ok, size))
            }
            BleProbeProtocol.T_REQUEST -> {
                val size = BleProbeProtocol.requestSize(msg)
                plog("I", "SERVER: phone requested $size bytes, sending")
                sendMessage(BleProbeProtocol.data(size))
            }
            else -> plog("W", "SERVER: unknown message type ${msg.firstOrNull()}")
        }
    }

    private fun sendMessage(msg: ByteArray) {
        if (!subscribed || device == null) {
            plog("W", "SERVER: cannot send, phone not subscribed")
            return
        }
        val chunks = LengthPrefixedFramer.chunk(
            LengthPrefixedFramer.encode(msg),
            BleConstants.chunkSize(mtu)
        )
        synchronized(lock) { notifyQueue.addAll(chunks) }
        pumpNotify()
    }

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
            plog("E", "SERVER: notify threw" + " " + e)
            false
        }
        if (!queued) {
            plog("W", "SERVER: notifyCharacteristicChanged returned false")
            synchronized(lock) { notifyInFlight = false; notifyQueue.clear() }
        }
    }
}
