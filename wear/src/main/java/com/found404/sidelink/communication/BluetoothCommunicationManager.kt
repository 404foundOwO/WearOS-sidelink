package com.found404.sidelink.communication

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.found404.sidelink.data.cache.IconCache
import com.found404.sidelink.data.model.NotificationData
import com.found404.sidelink.data.repository.WearMirrorRepository
import com.found404.sidelink.shared.CommunicationConstants
import com.found404.sidelink.shared.PeerInfo
import com.found404.sidelink.shared.Protocol
import com.found404.sidelink.shared.Transport
import com.found404.sidelink.shared.TransportState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import org.json.JSONObject
import java.io.*
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "SidelinkWearBT"
private const val NOTIFICATION_ID_MEDIA = 999
private const val ASSET_REQUEST_TIMEOUT_MS = 15_000L

enum class ConnectionStatus {
    DISCONNECTED,
    WAITING,
    CONNECTED
}

@Singleton
class BluetoothCommunicationManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: WearMirrorRepository
) {
    // Link handling lives in the transports; this class is the protocol layer. The watch listens on
    // RFCOMM and BLE at once, so the phone's setting alone decides which one is used.
    private val transport: Transport = CompositeServerTransport(
        RfcommServerTransport(context),
        BleServerTransport(context)
    )

    // Dedicated scope that survives service restarts (singleton lives as long as process)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val iconCache = IconCache(context)

    /** A notification posted without its icon, waiting for the phone to send it. */
    private class PendingIcon(val data: NotificationData, val actions: List<Pair<Int, String>>)
    private val pendingIcons = HashMap<String, MutableList<PendingIcon>>()
    /** Hashes we have asked the phone for and not heard back about yet. */
    private val requestedHashes: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    val connectionStatus: StateFlow<ConnectionStatus> = transport.state
        .map { it.toConnectionStatus() }
        .stateIn(scope, SharingStarted.Eagerly, transport.state.value.toConnectionStatus())

    val connectionState: StateFlow<Boolean> = transport.state
        .map { it == TransportState.CONNECTED }
        .stateIn(scope, SharingStarted.Eagerly, false)

    val lastError: StateFlow<String?> = transport.lastError

    /** What the phone said in its `hello`, or null if not connected / it is an old (v1) phone. */
    private val _peerInfo = MutableStateFlow<PeerInfo?>(null)
    val peerInfo: StateFlow<PeerInfo?> = _peerInfo.asStateFlow()

    private fun TransportState.toConnectionStatus() = when (this) {
        TransportState.DISCONNECTED -> ConnectionStatus.DISCONNECTED
        TransportState.CONNECTING -> ConnectionStatus.WAITING
        TransportState.CONNECTED -> ConnectionStatus.CONNECTED
    }

    private val _volumePercentage = MutableStateFlow<Int?>(null)
    val volumePercentage: StateFlow<Int?> = _volumePercentage.asStateFlow()

    // Accumulates MessagingStyle messages per notification ID so chat conversations
    // stack up properly even when the phone sends separate notifications for each message
    private val messagingStyleHistory = mutableMapOf<String, MutableList<Triple<String, String, Long>>>()
    private val progressSeqTracker = mutableMapOf<String, Long>()

    internal var mediaSession: MediaSessionCompat? = null

    companion object {
        @Volatile private var INSTANCE: BluetoothCommunicationManager? = null
        fun getInstance(context: Context): BluetoothCommunicationManager {
            return INSTANCE ?: throw IllegalStateException("Not initialized via Hilt")
        }
    }

    init {
        INSTANCE = this
        transport.onMessage = { line -> scope.launch { handleIncomingData(line) } }
        // Say hello whenever the link comes up; forget the peer when it goes down.
        scope.launch {
            var wasConnected = false
            transport.state.collect { st ->
                val connected = st == TransportState.CONNECTED
                if (connected != wasConnected) {
                    wasConnected = connected
                    if (connected) transport.send(Protocol.hello()) else _peerInfo.value = null
                }
            }
        }
        createNotificationChannel()
        scope.launch { iconCache.trim() }
    }

    fun getSessionToken(): MediaSessionCompat.Token? {
        if (mediaSession == null) initMediaSession()
        return mediaSession?.sessionToken
    }

    private fun initMediaSession() {
        try {
            mediaSession = MediaSessionCompat(context, "SidelinkMedia").apply {
                setFlags(
                    MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS
                )
                setCallback(object : MediaSessionCompat.Callback() {
                    override fun onPlay()           { sendMediaAction(CommunicationConstants.ACTION_PLAY) }
                    override fun onPause()          { sendMediaAction(CommunicationConstants.ACTION_PAUSE) }
                    override fun onSkipToNext()     { sendMediaAction(CommunicationConstants.ACTION_NEXT) }
                    override fun onSkipToPrevious() { sendMediaAction(CommunicationConstants.ACTION_PREVIOUS) }
                })
                isActive = false
            }
        } catch (e: Exception) {
            Log.e(TAG, "MediaSession init failed", e)
        }
    }

    // ── Link lifecycle ────────────────────────────────────────────────────────

    /** Safe to call repeatedly; restarts listening from scratch. */
    fun startServer() = transport.start()

    fun stop() {
        transport.stop()
        mediaSession?.release()
        mediaSession = null
    }

    // ── Incoming message handling ─────────────────────────────────────────────

    private var lastMediaData: com.found404.sidelink.data.model.MediaData? = null
    private var ongoingTimeoutJob: Job? = null
    private var lastTrackId: String? = null

    private suspend fun handleIncomingData(jsonString: String) = withContext(Dispatchers.Default) {
        try {
            val json = JSONObject(jsonString)
            val type = json.optString(CommunicationConstants.KEY_TYPE)

            when (type) {
                CommunicationConstants.TYPE_HELLO -> {
                    val info = Protocol.parseHello(json)
                    _peerInfo.value = info
                    Log.i(TAG, "SERVER: phone hello proto=${info.proto} features=${info.features}")
                    // Answer every phone hello. The watch's own state can stay "connected" while the phone
                    // moves between transports (RFCOMM <-> BLE), so a state change is not a reliable cue.
                    send(Protocol.hello())
                }

                CommunicationConstants.TYPE_ASSET_DATA -> handleAssetData(json)

                CommunicationConstants.TYPE_NOTIFICATION -> {
                    val notifId = json.getString(CommunicationConstants.KEY_ID)

                    // Parse MessagingStyle messages if present
                    val incomingMessages = mutableListOf<Triple<String, String, Long>>()
                    json.optJSONArray(CommunicationConstants.KEY_MESSAGES)?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val m = arr.getJSONObject(i)
                            incomingMessages.add(Triple(
                                m.optString(CommunicationConstants.KEY_MSG_SENDER),
                                m.optString(CommunicationConstants.KEY_MSG_TEXT),
                                m.optLong(CommunicationConstants.KEY_MSG_TIMESTAMP)
                            ))
                        }
                    }
                    // Accumulate: if phone sends MessagingStyle, replace history with new list
                    // (the phone already sends the full accumulated list from extractMessagingStyleFromNotification)
                    if (incomingMessages.isNotEmpty()) {
                        messagingStyleHistory[notifId] = incomingMessages
                    }

                    // Parse action buttons
                    val incomingActions = mutableListOf<Pair<Int, String>>()
                    json.optJSONArray(CommunicationConstants.KEY_ACTIONS)?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val a = arr.getJSONObject(i)
                            incomingActions.add(Pair(
                                a.getInt(CommunicationConstants.KEY_ACTION_INDEX),
                                a.getString(CommunicationConstants.KEY_ACTION_LABEL)
                            ))
                        }
                    }

                    val data = NotificationData(
                        id          = notifId,
                        packageName = json.getString(CommunicationConstants.KEY_PACKAGE),
                        appName     = json.optString(CommunicationConstants.KEY_APP_NAME).takeIf { it.isNotEmpty() },
                        title       = json.optString(CommunicationConstants.KEY_TITLE),
                        text        = json.optString(CommunicationConstants.KEY_TEXT),
                        icon        = null,
                        timestamp   = json.getLong(CommunicationConstants.KEY_TIMESTAMP),
                        iconBase64  = json.optString(CommunicationConstants.KEY_ICON),
                        iconHash    = json.optString(CommunicationConstants.KEY_ICON_HASH)
                            .takeIf { Protocol.isValidAssetHash(it) },
                        hasReply    = json.optBoolean(CommunicationConstants.KEY_HAS_REPLY, false),
                        progressMax = json.optInt(CommunicationConstants.KEY_PROGRESS_MAX, 0),
                        progressCurrent = json.optInt(CommunicationConstants.KEY_PROGRESS_CURRENT, 0),
                        progressIndeterminate = json.optBoolean(CommunicationConstants.KEY_PROGRESS_INDETERMINATE, false)
                    )

                    // Drop stale progress updates — only apply if seq is newer than last seen
                    val incomingSeq = json.optLong(CommunicationConstants.KEY_PROGRESS_SEQ, -1L)
                    val isStale = if (incomingSeq >= 0) {
                        val lastSeq = progressSeqTracker[notifId] ?: -1L
                        if (incomingSeq > lastSeq) progressSeqTracker[notifId] = incomingSeq
                        incomingSeq <= lastSeq
                    } else false

                    if (!isStale) {
                        repository.addOrUpdateNotification(data)
                        withContext(Dispatchers.Main) {
                            showNativeNotification(data, messagingStyleHistory[notifId], incomingActions)
                            sendNotifAck(data.id)
                        }
                    }
                }

                CommunicationConstants.TYPE_MEDIA_STATUS -> {
                    val currentTrackId = json.optString("trackId")
                    val artworkBase64  = json.optString(CommunicationConstants.KEY_ARTWORK)
                    val mediaData = com.found404.sidelink.data.model.MediaData(
                        title       = json.optString(CommunicationConstants.KEY_TITLE),
                        artist      = json.optString(CommunicationConstants.KEY_ARTIST),
                        album       = json.optString(CommunicationConstants.KEY_ALBUM),
                        artwork     = null,
                        isPlaying   = json.optBoolean(CommunicationConstants.KEY_IS_PLAYING, false),
                        packageName = json.optString(CommunicationConstants.KEY_PACKAGE),
                        artworkBase64 = artworkBase64
                    )
                    if (mediaData != lastMediaData || currentTrackId != lastTrackId) {
                        lastMediaData = mediaData
                        lastTrackId   = currentTrackId
                        repository.updateMedia(mediaData)
                        withContext(Dispatchers.Main) {
                            updateMediaSession(mediaData)
                            showNativeMediaNotification(mediaData)
                            handleOngoingLifecycle(mediaData.isPlaying)
                        }
                    }
                }

                CommunicationConstants.TYPE_MEDIA_CLEARED -> {
                    lastMediaData = null
                    repository.updateMedia(null)
                    withContext(Dispatchers.Main) {
                        mediaSession?.isActive = false
                        cancelNativeMediaNotification()
                    }
                }

                CommunicationConstants.TYPE_DISMISS -> {
                    val id = json.getString(CommunicationConstants.KEY_ID)
                    repository.removeNotification(id)
                    messagingStyleHistory.remove(id)
                    progressSeqTracker.remove(id)
                    withContext(Dispatchers.Main) { 
                        cancelNativeNotification(id)
                        sendNotifAck(id)
                    }
                }

                CommunicationConstants.TYPE_SYNC_ALL -> {
                    val ids = json.optJSONArray(CommunicationConstants.KEY_DATA)
                    if (ids != null) {
                        val idList = mutableSetOf<String>()
                        for (i in 0 until ids.length()) {
                            idList.add(ids.getString(i))
                        }
                        val currentNotifs = repository.notifications.first()
                        currentNotifs.forEach { notif ->
                            if (!idList.contains(notif.id)) {
                                repository.removeNotification(notif.id)
                                messagingStyleHistory.remove(notif.id)
                                withContext(Dispatchers.Main) { cancelNativeNotification(notif.id) }
                            }
                        }
                    }
                }

                CommunicationConstants.TYPE_VOLUME_STATE -> {
                    _volumePercentage.value = json.optInt(CommunicationConstants.KEY_VALUE)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "SERVER: parse error: ${e.message}")
        }
    }

    // ── Send helpers ──────────────────────────────────────────────────────────

    fun sendReply(id: String, text: String) {
        send(JSONObject().apply {
            put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_REPLY)
            put(CommunicationConstants.KEY_ID, id)
            put(CommunicationConstants.KEY_TEXT, text)
        }.toString())
    }

    fun sendDismiss(id: String) {
        send(JSONObject().apply {
            put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_DISMISS)
            put(CommunicationConstants.KEY_ID, id)
        }.toString())
    }

    fun sendMediaAction(action: String) = send(JSONObject().apply {
        put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_MEDIA_CONTROL)
        put(CommunicationConstants.KEY_ACTION, action)
    }.toString())

    fun sendBatteryStatus(json: String) = send(json)

    fun sendVolumeDelta(delta: Float) = send(JSONObject().apply {
        put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_VOLUME_DELTA)
        put(CommunicationConstants.KEY_VALUE, delta)
    }.toString())

    fun sendActionTrigger(notificationId: String, actionIndex: Int) = send(JSONObject().apply {
        put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_ACTION_TRIGGER)
        put(CommunicationConstants.KEY_ID, notificationId)
        put(CommunicationConstants.KEY_ACTION_INDEX, actionIndex)
    }.toString())

    fun sendOpenOnPhone(notificationId: String) = send(JSONObject().apply {
        put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_OPEN_ON_PHONE)
        put(CommunicationConstants.KEY_ID, notificationId)
    }.toString())

    private fun sendNotifAck(id: String) = send(JSONObject().apply {
        put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_NOTIF_ACK)
        put(CommunicationConstants.KEY_DATA, id)
    }.toString())

    private fun send(data: String) = transport.send(data)


    // ── Notification helpers ──────────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = android.app.NotificationChannel(
            "mirrored_notifs", "Mirrored Notifications", NotificationManager.IMPORTANCE_DEFAULT
        ).apply { description = "Notifications mirrored from your phone" }
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    /** The phone answered an asset_request (or said it no longer has it). */
    private suspend fun handleAssetData(json: JSONObject) {
        val hash = json.optString(CommunicationConstants.KEY_HASH)
        if (!Protocol.isValidAssetHash(hash)) return
        val stored = if (json.optBoolean(CommunicationConstants.KEY_MISSING, false)) {
            iconCache.markMissing(hash)
            false
        } else {
            val bytes = try {
                android.util.Base64.decode(json.optString(CommunicationConstants.KEY_DATA), android.util.Base64.DEFAULT)
            } catch (_: Exception) { ByteArray(0) }
            iconCache.put(hash, bytes)
        }
        requestedHashes.remove(hash)
        val waiting = synchronized(pendingIcons) { pendingIcons.remove(hash) } ?: return
        if (!stored) return // those notifications simply stay without an icon
        withContext(Dispatchers.Main) {
            // quiet = true: updating the icon must not buzz the watch a second time
            waiting.forEach { showNativeNotification(it.data, messagingStyleHistory[it.data.id], it.actions, quiet = true) }
        }
    }

    /** Ask the phone for an icon we do not have. One request per hash, with a timeout. */
    private fun requestIcon(data: NotificationData, actions: List<Pair<Int, String>>) {
        val hash = data.iconHash ?: return
        if (iconCache.isMissing(hash)) return
        val firstWaiter = synchronized(pendingIcons) {
            val list = pendingIcons.getOrPut(hash) { mutableListOf() }
            list.removeAll { it.data.id == data.id }
            list.add(PendingIcon(data, actions))
            list.size == 1 && pendingIcons.containsKey(hash) && !requestedHashes.contains(hash)
        }
        if (!firstWaiter) return
        requestedHashes.add(hash)
        send(JSONObject().apply {
            put(CommunicationConstants.KEY_TYPE, CommunicationConstants.TYPE_ASSET_REQUEST)
            put(CommunicationConstants.KEY_KIND, CommunicationConstants.KIND_ICON)
            put(CommunicationConstants.KEY_HASH, hash)
        }.toString())
        scope.launch {
            delay(ASSET_REQUEST_TIMEOUT_MS)
            synchronized(pendingIcons) { pendingIcons.remove(hash) }
            requestedHashes.remove(hash)
        }
    }
    private fun showNativeNotification(data: NotificationData, messages: List<Triple<String, String, Long>>? = null, actions: List<Pair<Int, String>> = emptyList(), quiet: Boolean = false) {
        try {
            val nm = NotificationManagerCompat.from(context)

            val replyIntent = Intent(context, WearNotificationReceiver::class.java).apply {
                action = "com.found404.sidelink.ACTION_REPLY"
                putExtra("notification_id", data.id)
            }
            val replyPendingIntent = PendingIntent.getBroadcast(
                context, data.id.hashCode(), replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            val remoteInput = androidx.core.app.RemoteInput.Builder("extra_reply")
                .setLabel("Reply").build()
            val replyAction = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send, "Reply", replyPendingIntent
            ).addRemoteInput(remoteInput).build()

            val dismissIntent = Intent(context, WearNotificationReceiver::class.java).apply {
                action = "com.found404.sidelink.ACTION_DISMISS"
                putExtra("notification_id", data.id)
            }
            val dismissPendingIntent = PendingIntent.getBroadcast(
                context, data.id.hashCode() + 1, dismissIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            scope.launch {
                val iconBitmap = when {
                    // Old phone: the image came inline
                    !data.iconBase64.isNullOrEmpty() -> runCatching {
                        withContext(Dispatchers.Default) {
                            val bytes = android.util.Base64.decode(data.iconBase64, android.util.Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }
                    }.getOrNull()
                    // New phone: look the hash up locally; on a miss show the notification now, icon follows
                    data.iconHash != null -> withContext(Dispatchers.IO) { iconCache.get(data.iconHash) }
                        .also { if (it == null && !quiet) requestIcon(data, actions) }
                    else -> null
                }
                withContext(Dispatchers.Main) {
                    val builder = NotificationCompat.Builder(context, "mirrored_notifs")
                        .setSmallIcon(android.R.drawable.stat_notify_chat)
                        .setLargeIcon(iconBitmap)
                        .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                        .setOnlyAlertOnce(quiet)
                        .setAutoCancel(true)
                        .setDeleteIntent(dismissPendingIntent)
                        .apply { if (data.hasReply) addAction(replyAction) }
                        .apply {
                            actions.forEach { (index, label) ->
                                val actionIntent = Intent(context, WearNotificationReceiver::class.java).apply {
                                    action = "com.found404.sidelink.ACTION_TRIGGER"
                                    putExtra("notification_id", data.id)
                                    putExtra("action_index", index)
                                }
                                val actionPendingIntent = PendingIntent.getBroadcast(
                                    context, (data.id.hashCode() + index + 100),
                                    actionIntent,
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                )
                                addAction(NotificationCompat.Action.Builder(
                                    android.R.drawable.ic_menu_send, label, actionPendingIntent
                                ).build())
                            }
                            // "Show on phone" always last
                            val openIntent = Intent(context, WearNotificationReceiver::class.java).apply {
                                action = "com.found404.sidelink.OPEN_ON_PHONE"
                                putExtra("notification_id", data.id)
                            }
                            val openPendingIntent = PendingIntent.getBroadcast(
                                context, (data.id.hashCode() + 999),
                                openIntent,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                            addAction(NotificationCompat.Action.Builder(
                                android.R.drawable.ic_menu_share, "Show on phone", openPendingIntent
                            ).build())
                        }

                    if (!messages.isNullOrEmpty()) {
                        // Use MessagingStyle for chat-style rendering on the watch
                        val me = androidx.core.app.Person.Builder().setName("Me").build()
                        val style = NotificationCompat.MessagingStyle(me)
                            .setConversationTitle(data.title)
                        val senderIcon = iconBitmap?.let {
                            androidx.core.graphics.drawable.IconCompat.createWithBitmap(it)
                        }
                        messages.forEach { (sender, text, ts) ->
                            val person = androidx.core.app.Person.Builder()
                                .setName(sender)
                                .apply { senderIcon?.let { setIcon(it) } }
                                .build()
                            style.addMessage(text, ts, person)
                        }
                        builder.setStyle(style)
                    } else {
                        builder.setContentTitle(data.title)
                            .setContentText(data.text)
                    }

                    if (data.progressIndeterminate || data.progressMax > 0) {
                        builder.setProgress(data.progressMax, data.progressCurrent, data.progressIndeterminate)
                    }

                    nm.notify(data.id.hashCode(), builder.build())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "showNativeNotification failed", e)
        }
    }

    private suspend fun updateMediaSession(mediaData: com.found404.sidelink.data.model.MediaData) {
        try {
            if (mediaSession == null) initMediaSession()
            mediaSession?.isActive = true
            val art = mediaData.artworkBase64?.takeIf { it.isNotEmpty() }?.let { b64 ->
                runCatching {
                    withContext(Dispatchers.Default) {
                        val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }
                }.getOrNull()
            }
            mediaSession?.setMetadata(MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, mediaData.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, mediaData.artist)
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, mediaData.album)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, -1L)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
                .build())
            val state = if (mediaData.isPlaying) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED
            mediaSession?.setPlaybackState(PlaybackStateCompat.Builder()
                .setState(state, 0L, 1f)
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                ).build())
        } catch (e: Exception) {
            Log.e(TAG, "updateMediaSession failed", e)
        }
    }

    private fun showNativeMediaNotification(mediaData: com.found404.sidelink.data.model.MediaData) {
        try {
            val nm = NotificationManagerCompat.from(context)
            val flag = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

            val prevPending    = PendingIntent.getBroadcast(context, 10,
                Intent(context, WearNotificationReceiver::class.java).apply { action = "com.found404.sidelink.CMD_MEDIA_PREV" }, flag)
            val playPausePending = PendingIntent.getBroadcast(context, 11,
                Intent(context, WearNotificationReceiver::class.java).apply {
                    action = if (mediaData.isPlaying) "com.found404.sidelink.CMD_MEDIA_PAUSE"
                             else "com.found404.sidelink.CMD_MEDIA_PLAY"
                }, flag)
            val nextPending    = PendingIntent.getBroadcast(context, 12,
                Intent(context, WearNotificationReceiver::class.java).apply { action = "com.found404.sidelink.CMD_MEDIA_NEXT" }, flag)
            val touchPending   = PendingIntent.getActivity(context, 0,
                Intent(context, com.found404.sidelink.MainActivity::class.java), flag)

            scope.launch {
                val art = mediaData.artworkBase64?.takeIf { it.isNotEmpty() }?.let { b64 ->
                    runCatching {
                        withContext(Dispatchers.Default) {
                            val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                        }
                    }.getOrNull()
                }
                withContext(Dispatchers.Main) {
                    val builder = NotificationCompat.Builder(context, "mirrored_notifs")
                        .setSmallIcon(android.R.drawable.ic_media_play)
                        .setContentTitle(mediaData.title ?: "Unknown Track")
                        .setContentText(mediaData.artist ?: "Unknown Artist")
                        .setLargeIcon(art)
                        .setOngoing(true)
                        .setContentIntent(touchPending)
                        .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                        .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                        .addAction(android.R.drawable.ic_media_previous, "Previous", prevPending)
                        .addAction(if (mediaData.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play, "Play/Pause", playPausePending)
                        .addAction(android.R.drawable.ic_media_next, "Next", nextPending)
                        .setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                            .setMediaSession(mediaSession?.sessionToken)
                            .setShowActionsInCompactView(0, 1, 2))
                    try {
                        val ongoing = OngoingActivity.Builder(context, NOTIFICATION_ID_MEDIA, builder)
                            .setStaticIcon(android.R.drawable.ic_media_play)
                            .setTouchIntent(touchPending)
                            .setStatus(Status.Builder().addTemplate("${mediaData.title} - ${mediaData.artist}").build())
                            .build()
                        ongoing.apply(context)
                    } catch (_: Exception) {}
                    nm.notify(NOTIFICATION_ID_MEDIA, builder.build())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "showNativeMediaNotification failed", e)
        }
    }

    private fun handleOngoingLifecycle(isPlaying: Boolean) {
        ongoingTimeoutJob?.cancel()
        if (!isPlaying) {
            ongoingTimeoutJob = scope.launch {
                delay(5 * 60 * 1000L)
                cancelNativeMediaNotification()
                mediaSession?.isActive = false
            }
        }
    }

    private fun cancelNativeMediaNotification() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_MEDIA)
    }

    private fun cancelNativeNotification(id: String) {
        NotificationManagerCompat.from(context).cancel(id.hashCode())
    }
}
