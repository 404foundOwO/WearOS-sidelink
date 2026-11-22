package com.found404.sidelink.communication

import android.content.Context
import android.graphics.Bitmap
import android.os.PowerManager
import android.util.Log
import com.found404.sidelink.data.model.MediaData
import com.found404.sidelink.data.model.NotificationData
import com.found404.sidelink.data.repository.SettingsRepository
import com.found404.sidelink.shared.CommunicationConstants
import com.found404.sidelink.shared.PeerInfo
import com.found404.sidelink.shared.Protocol
import com.found404.sidelink.shared.TransportState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED
}

/**
 * Phone-side protocol layer: builds and parses messages, tracks delivery (acks, resend,
 * progress throttling) and exposes the connection state to the UI. All socket/link handling
 * lives in the [transport] (currently RFCOMM).
 */
class BluetoothCommunicationManager private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val transport = SwitchingClientTransport(RfcommClientTransport(context), BleClientTransport(context))

    private var observeJob: Job? = null
    @Volatile private var started = false
    @Volatile private var includeNotificationIcons = true

    private val iconStore = IconStore()

    private val _watchBatteryLevel = MutableStateFlow<Int?>(null)
    val watchBatteryLevel: StateFlow<Int?> = _watchBatteryLevel.asStateFlow()

    /** What the watch said in its `hello`, or null if not connected / it is an old (v1) watch. */
    private val _peerInfo = MutableStateFlow<PeerInfo?>(null)
    val peerInfo: StateFlow<PeerInfo?> = _peerInfo.asStateFlow()

    val connectionStatus: StateFlow<ConnectionStatus> = transport.state
        .map { it.toConnectionStatus() }
        .stateIn(scope, SharingStarted.Eagerly, transport.state.value.toConnectionStatus())

    val connectionState: StateFlow<Boolean> = transport.state
        .map { it == TransportState.CONNECTED }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val lastError: StateFlow<String?> = transport.lastError

    var listener: BluetoothMessageListener? = null
    private val unacknowledgedNotifications = mutableMapOf<String, NotificationData>()
    private val pendingDismissals = mutableSetOf<String>()
    private val progressRateLimit = mutableMapOf<String, Long>()
    private val progressPendingFlush = mutableMapOf<String, Job>()
    private val progressSequence = mutableMapOf<String, Long>()
    private val wakeLock: PowerManager.WakeLock by lazy {
        (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Sidelink:BluetoothSend")
    }

    init {
        transport.onMessage = { line -> onTransportMessage(line) }
        // Translate link state changes into listener callbacks (true on connect, false on loss).
        scope.launch {
            var wasConnected = false
            transport.state.collect { s ->
                val connected = s == TransportState.CONNECTED
                if (connected != wasConnected) {
                    wasConnected = connected
                    if (connected) {
                        transport.send(Protocol.hello())
                    } else {
                        _peerInfo.value = null
                    }
                    withContext(Dispatchers.Main.immediate) {
                        listener?.onConnectionStateChanged(connected)
                    }
                }
            }
        }
    }

    private fun TransportState.toConnectionStatus() = when (this) {
        TransportState.DISCONNECTED -> ConnectionStatus.DISCONNECTED
        TransportState.CONNECTING -> ConnectionStatus.CONNECTING
        TransportState.CONNECTED -> ConnectionStatus.CONNECTED
    }


    interface BluetoothMessageListener {
        fun onDismissReceived(notificationId: String)
        fun onReplyReceived(notificationId: String, message: String)
        fun onMediaActionReceived(action: String)
        fun onVolumeDeltaReceived(delta: Float)
        fun onWatchBatteryReceived(level: Int)
        fun onConnectionStateChanged(connected: Boolean)
        fun onActionTriggerReceived(notificationId: String, actionIndex: Int)
        fun onOpenOnPhoneReceived(notificationId: String)
    }

    /**
     * Single entry point for connection lifecycle. Observes saved watch address and
     * connects automatically; safe to call from Application, Service, and ViewModel.
     */
    fun ensureStarted(settingsRepository: SettingsRepository) {
        synchronized(this) {
            if (started) return
            started = true
        }
        observeJob?.cancel()
        observeJob = scope.launch {
            // Choose the transport before connecting, so we never briefly connect on the wrong one.
            transport.select(settingsRepository.useBleEnabled.first())
            settingsRepository.targetDeviceAddress.collectLatest { address ->
                if (address == null) {
                    transport.stop()
                } else {
                    transport.connectTo(address)
                }
            }
        }
        scope.launch {
            // Later changes of the setting switch the live connection
            settingsRepository.useBleEnabled.drop(1).collect { transport.select(it) }
        }
        scope.launch {
            settingsRepository.autoReconnectEnabled.collect { transport.autoReconnectEnabled = it }
        }
        scope.launch {
            settingsRepository.keepAliveIntervalSec.collect { transport.keepAliveIntervalSec = it }
        }
        scope.launch {
            settingsRepository.reconnectionTimeout.collect { transport.firstRetryDelayMs = it }
        }
        scope.launch {
            settingsRepository.mirrorNotificationIcons.collect { includeNotificationIcons = it }
        }
        scope.launch {
            settingsRepository.connectHfpEnabled.collect { transport.connectHfpEnabled = it }
        }
    }

    /** User tapped Connect — bypass backoff and retry immediately. */
    fun connectNow() = transport.connectNow()

    /** @deprecated Use [ensureStarted] + saved address, or [connectNow]. Kept for compatibility. */
    fun connect(address: String) = transport.connectTo(address)

    fun forceReconnect() = connectNow()

    fun stopConnection() = transport.stop()

    /** Runs on the transport's reader thread. */
    private fun onTransportMessage(jsonString: String) {
        try {
            val json = JSONObject(jsonString)
            if (json.optString(CommunicationConstants.KEY_TYPE) == CommunicationConstants.TYPE_BATTERY_STATUS) {
                val level = json.optInt(CommunicationConstants.KEY_BATTERY_LEVEL, -1)
                if (level >= 0) _watchBatteryLevel.value = level
            }
        } catch (e: Exception) {
            Log.e(TAG, "CLIENT: line parse error: ${e.message}")
            return
        }
        handleIncomingData(jsonString)
    }


    private fun handleIncomingData(jsonString: String) {
        scope.launch(Dispatchers.Default) {
            try {
                val json = JSONObject(jsonString)
                val type = json.optString(CommunicationConstants.KEY_TYPE)

                withContext(Dispatchers.Main.immediate) {
                    when (type) {
                        CommunicationConstants.TYPE_HELLO -> {
                            val info = Protocol.parseHello(json)
                            _peerInfo.value = info
                            Log.i(TAG, "CLIENT: watch hello proto=${info.proto} features=${info.features}")
                        }
                        CommunicationConstants.TYPE_ASSET_REQUEST -> {
                            val hash = json.optString(CommunicationConstants.KEY_HASH)
                            scope.launch(Dispatchers.Default) { answerAssetRequest(hash) }
                        }
                        CommunicationConstants.TYPE_NOTIF_ACK -> {
                            val id = json.optString(CommunicationConstants.KEY_DATA)
                            synchronized(unacknowledgedNotifications) {
                                unacknowledgedNotifications.remove(id)
                            }
                            synchronized(pendingDismissals) {
                                pendingDismissals.remove(id)
                            }
                        }
                        CommunicationConstants.TYPE_DISMISS -> listener?.onDismissReceived(json.getString(CommunicationConstants.KEY_ID))
                        CommunicationConstants.TYPE_REPLY -> listener?.onReplyReceived(
                            json.getString(CommunicationConstants.KEY_ID),
                            json.getString(CommunicationConstants.KEY_TEXT)
                        )
                        CommunicationConstants.TYPE_MEDIA_CONTROL -> listener?.onMediaActionReceived(json.getString(CommunicationConstants.KEY_ACTION))
                        CommunicationConstants.TYPE_VOLUME_DELTA -> listener?.onVolumeDeltaReceived(json.optDouble(CommunicationConstants.KEY_VALUE).toFloat())
                        CommunicationConstants.TYPE_BATTERY_STATUS -> listener?.onWatchBatteryReceived(json.optInt(CommunicationConstants.KEY_BATTERY_LEVEL, -1))
                        CommunicationConstants.TYPE_ACTION_TRIGGER -> listener?.onActionTriggerReceived(
                            json.getString(CommunicationConstants.KEY_ID),
                            json.getInt(CommunicationConstants.KEY_ACTION_INDEX)
                        )
                        CommunicationConstants.TYPE_OPEN_ON_PHONE -> listener?.onOpenOnPhoneReceived(
                            json.getString(CommunicationConstants.KEY_ID)
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "CLIENT: parse error: ${e.message}")
            }
        }
    }

    /** The watch missed an icon in its cache: send the small WebP, or say we no longer have it. */
    private fun answerAssetRequest(hash: String) {
        if (!Protocol.isValidAssetHash(hash)) return
        val bitmap = iconStore.get(hash)
        val json = JSONObject().apply {
            put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_ASSET_DATA)
            put(CommunicationConstants.KEY_KIND, CommunicationConstants.KIND_ICON)
            put(CommunicationConstants.KEY_HASH, hash)
            if (bitmap == null) {
                put(CommunicationConstants.KEY_MISSING, true)
            } else {
                val bytes = IconAssets.encodeWebp(bitmap)
                put(CommunicationConstants.KEY_DATA, android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
            }
        }
        Log.d(TAG, "CLIENT: asset $hash -> ${if (bitmap == null) "missing" else "sent"}")
        send(json.toString())
    }

    fun sendNotification(notification: NotificationData) = scope.launch {
        synchronized(unacknowledgedNotifications) {
            unacknowledgedNotifications[notification.id] = notification
            if (unacknowledgedNotifications.size > 50) {
                unacknowledgedNotifications.remove(unacknowledgedNotifications.keys.first())
            }
        }
        sendNotificationInternal(notification)

        delay(5000)
        val stillUnacked = synchronized(unacknowledgedNotifications) {
            unacknowledgedNotifications.containsKey(notification.id)
        }
        if (stillUnacked && connectionState.value) {
            sendNotificationInternal(notification)
        }
    }

    private fun sendNotificationInternal(notification: NotificationData) {
        if (!connectionState.value) return
        scope.launch {
            try {
                // Throttle progress notifications: send immediately if outside window,
                // otherwise schedule a flush of the latest value after the window expires
                val hasProgress = notification.progressIndeterminate || notification.progressMax > 0
                if (hasProgress) {
                    val now = System.currentTimeMillis()
                    val last = synchronized(progressRateLimit) { progressRateLimit[notification.id] ?: 0L }
                    if (now - last < 800L) {
                        // Within window — cancel previous pending flush and schedule a new one
                        synchronized(progressPendingFlush) {
                            progressPendingFlush[notification.id]?.cancel()
                            progressPendingFlush[notification.id] = scope.launch {
                                delay(800L - (now - last))
                                synchronized(progressRateLimit) { progressRateLimit[notification.id] = System.currentTimeMillis() }
                                sendNotificationPayload(notification)
                            }
                        }
                        return@launch
                    }
                    synchronized(progressRateLimit) { progressRateLimit[notification.id] = now }
                    // Cancel any pending flush since we're sending now
                    synchronized(progressPendingFlush) {
                        progressPendingFlush[notification.id]?.cancel()
                        progressPendingFlush.remove(notification.id)
                    }
                }
                sendNotificationPayload(notification)
            } catch (e: Exception) {
                Log.e(TAG, "CLIENT: notify sync failed", e)
            }
        }
    }

    private suspend fun sendNotificationPayload(notification: NotificationData, iconBase64: String? = null) {
        // With asset_cache the icon travels as a small hash and the watch asks for the image only on a
        // miss. Without it (old watch, or hello not received yet) fall back to the inline PNG.
        val useAssetCache = _peerInfo.value?.supports(Protocol.FEATURE_ASSET_CACHE) == true
        var iconHash: String? = null
        val sourceIcon = notification.icon
        val icon: String? = when {
            !includeNotificationIcons || sourceIcon == null -> null
            useAssetCache -> {
                iconHash = withContext(Dispatchers.Default) { iconStore.register(sourceIcon) }
                null
            }
            else -> iconBase64 ?: sourceIcon.toBase64Png()
        }
        val seq = if (notification.progressIndeterminate || notification.progressMax > 0) {
            synchronized(progressSequence) {
                val next = System.currentTimeMillis()
                progressSequence[notification.id] = next
                next
            }
        } else -1L
        val json = JSONObject().apply {
                    put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_NOTIFICATION)
                    put(CommunicationConstants.KEY_ID, notification.id)
                    put(CommunicationConstants.KEY_PACKAGE, notification.packageName)
                    put(CommunicationConstants.KEY_TITLE, notification.title ?: "")
                    put(CommunicationConstants.KEY_TEXT, notification.text ?: "")
                    put(CommunicationConstants.KEY_TIMESTAMP, notification.timestamp)
                    put(CommunicationConstants.KEY_HAS_REPLY, notification.hasReply)
                    notification.appName?.let { put(CommunicationConstants.KEY_APP_NAME, it) }
                    icon?.let { put(CommunicationConstants.KEY_ICON, it) }
                    iconHash?.let { put(CommunicationConstants.KEY_ICON_HASH, it) }
                    if (notification.messages.isNotEmpty()) {
                        val arr = org.json.JSONArray()
                        notification.messages.forEach { msg ->
                            arr.put(JSONObject().apply {
                                put(CommunicationConstants.KEY_MSG_SENDER, msg.sender)
                                put(CommunicationConstants.KEY_MSG_TEXT, msg.text)
                                put(CommunicationConstants.KEY_MSG_TIMESTAMP, msg.timestamp)
                            })
                        }
                        put(CommunicationConstants.KEY_MESSAGES, arr)
                    }
                    if (notification.actions.isNotEmpty()) {
                        val arr = org.json.JSONArray()
                        notification.actions.forEach { action ->
                            arr.put(JSONObject().apply {
                                put(CommunicationConstants.KEY_ACTION_INDEX, action.index)
                                put(CommunicationConstants.KEY_ACTION_LABEL, action.label)
                            })
                        }
                        put(CommunicationConstants.KEY_ACTIONS, arr)
                    }
                    if (notification.progressIndeterminate || notification.progressMax > 0) {
                        put(CommunicationConstants.KEY_PROGRESS_MAX, notification.progressMax)
                        put(CommunicationConstants.KEY_PROGRESS_CURRENT, notification.progressCurrent)
                        put(CommunicationConstants.KEY_PROGRESS_INDETERMINATE, notification.progressIndeterminate)
                        put(CommunicationConstants.KEY_PROGRESS_SEQ, seq)
                    }
                }
        sendWithWakeLock(json.toString())
    }

    fun sendVolumeState(percentage: Int) = scope.launch {
        if (!connectionState.value) return@launch
        try {
            val json = JSONObject().apply {
                put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_VOLUME_STATE)
                put(CommunicationConstants.KEY_VALUE, percentage)
            }
            send(json.toString())
        } catch (e: Exception) {
            Log.e(TAG, "CLIENT: volume state sync failed", e)
        }
    }

    private fun sendWithWakeLock(data: String) {
        try {
            wakeLock.acquire(3000)
            send(data)
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    fun updateMediaStatus(mediaData: MediaData?) = scope.launch {
        if (!connectionState.value) return@launch
        try {
            if (mediaData == null) {
                send(JSONObject().apply { put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_MEDIA_CLEARED) }.toString())
                return@launch
            }

            val artworkBase64 = mediaData.artwork?.toBase64()
            val json = JSONObject().apply {
                put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_MEDIA_STATUS)
                put(CommunicationConstants.KEY_TITLE, mediaData.title ?: "")
                put(CommunicationConstants.KEY_ARTIST, mediaData.artist ?: "")
                put(CommunicationConstants.KEY_ALBUM, mediaData.album ?: "")
                put(CommunicationConstants.KEY_IS_PLAYING, mediaData.isPlaying)
                put(CommunicationConstants.KEY_PACKAGE, mediaData.packageName ?: "")
                put("trackId", "${mediaData.title}${mediaData.artist}${mediaData.packageName}")
                artworkBase64?.let { put(CommunicationConstants.KEY_ARTWORK, it) }
            }
            send(json.toString())
        } catch (e: Exception) {
            Log.e(TAG, "CLIENT: media sync failed", e)
        }
    }

    fun sendSyncAll(ids: List<String>) = scope.launch {
        if (!connectionState.value) return@launch
        try {
            val json = JSONObject().apply {
                put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_SYNC_ALL)
                val array = JSONArray()
                ids.forEach { array.put(it) }
                put(CommunicationConstants.KEY_DATA, array)
            }
            send(json.toString())
        } catch (e: Exception) {
            Log.e(TAG, "CLIENT: sync all failed", e)
        }
    }

    fun dismissNotification(id: String) = scope.launch {
        synchronized(progressRateLimit) { progressRateLimit.remove(id) }
        synchronized(progressSequence) { progressSequence.remove(id) }
        synchronized(progressPendingFlush) {
            progressPendingFlush[id]?.cancel()
            progressPendingFlush.remove(id)
        }
        synchronized(pendingDismissals) {
            pendingDismissals.add(id)
            if (pendingDismissals.size > 100) {
                pendingDismissals.remove(pendingDismissals.first())
            }
        }
        dismissNotificationInternal(id)
    }

    private fun dismissNotificationInternal(id: String) {
        if (!connectionState.value) return
        scope.launch {
            try {
                val json = JSONObject().apply {
                    put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_DISMISS)
                    put(CommunicationConstants.KEY_ID, id)
                }
                send(json.toString())
            } catch (e: Exception) {
                Log.e(TAG, "CLIENT: dismiss sync failed", e)
            }
        }
    }


    private fun send(data: String) = transport.send(data)

    /** App/process shutdown only — do not call when a service stops. */
    fun release() {
        transport.release()
        started = false
        observeJob?.cancel()
        observeJob = null
        scope.cancel()
    }

    /** @deprecated Use [stopConnection] or [release]. */
    fun close() = release()

    private suspend fun Bitmap.toBase64(): String = withContext(Dispatchers.Default) {
        val os = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.JPEG, 75, os)
        android.util.Base64.encodeToString(os.toByteArray(), android.util.Base64.NO_WRAP)
    }

    private suspend fun Bitmap.toBase64Png(): String = withContext(Dispatchers.Default) {
        val os = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.PNG, 100, os)
        android.util.Base64.encodeToString(os.toByteArray(), android.util.Base64.NO_WRAP)
    }


    companion object {
        private const val TAG = "SidelinkPhoneBT"

        @Volatile private var INSTANCE: BluetoothCommunicationManager? = null
        fun getInstance(context: Context) = INSTANCE ?: synchronized(this) {
            INSTANCE ?: BluetoothCommunicationManager(context.applicationContext).also { INSTANCE = it }
        }
    }
}
