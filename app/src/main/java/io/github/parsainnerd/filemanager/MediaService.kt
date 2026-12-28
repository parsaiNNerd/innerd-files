package io.github.parsainnerd.filemanager

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.parsainnerd.filemanager.core.FileEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Shared reactive state for the built-in music player. */
object MusicState {
    var playlist by mutableStateOf<List<FileEntry>>(emptyList())
    var index by mutableIntStateOf(0)
    var isPlaying by mutableStateOf(false)
    var positionMs by mutableIntStateOf(0)
    var durationMs by mutableIntStateOf(0)
    var repeatMode by mutableStateOf(RepeatMode.OFF)
    var shuffle by mutableStateOf(false)
    var title by mutableStateOf("")
    var artist by mutableStateOf("")
    var art by mutableStateOf<Bitmap?>(null)
    var error by mutableStateOf<String?>(null)

    /** True while the service holds a player, playing or paused. */
    var active = false

    val current: FileEntry?
        get() = playlist.getOrNull(index)
}

/**
 * Foreground service that owns the platform [MediaPlayer] for background music
 * playback, audio focus, MediaSession, and notification transport controls.
 */
class MediaService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var ticker: Job? = null
    private var player: MediaPlayer? = null
    private var session: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var focusRequest: AudioFocusRequest? = null

    /** The player can be started, paused and seeked. */
    private var prepared = false

    /** Set only when a short interruption (a call) paused music that was playing. */
    private var resumeAfterFocus = false

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausePlayback()
                abandonAudioFocus()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (MusicState.isPlaying) {
                    resumeAfterFocus = true
                    pausePlayback(interrupted = true)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (resumeAfterFocus && player != null) resumePlayback()
                resumeAfterFocus = false
            }
        }
    }

    /** Headphones unplugged or Bluetooth gone: pause and stay paused. */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && player != null) {
                pausePlayback()
            }
        }
    }

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.attach(applicationContext)
        val noisy = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(noisyReceiver, noisy, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(noisyReceiver, noisy)
        }
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                localizedContext(this).getString(R.string.notification_channel_media),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
        session = MediaSession(this, "FilesMusic").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = resumePlayback()
                override fun onPause() = pausePlayback()
                override fun onSkipToNext() = skipNext(fromCompletion = false)
                override fun onSkipToPrevious() = skipPrevious()
                override fun onSeekTo(pos: Long) = seekTo(pos.toInt())
                override fun onStop() = stopAndDismiss()
                override fun onCustomAction(action: String, extras: Bundle?) {
                    if (action == ACTION_STOP) stopAndDismiss()
                }
            })
            setSessionActivity(openPlayerIntent())
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_AT -> startTrack(intent.getIntExtra(EXTRA_INDEX, MusicState.index))
            ACTION_TOGGLE -> if (MusicState.isPlaying) pausePlayback() else resumePlayback()
            ACTION_NEXT -> skipNext(fromCompletion = false)
            ACTION_PREV -> skipPrevious()
            ACTION_SEEK -> seekTo(intent.getIntExtra(EXTRA_POSITION, 0))
            ACTION_STOP -> stopAndDismiss()
            ACTION_REFRESH -> if (MusicState.active) updateNotification()
        }
        // A button of a leftover notification must not leave an empty service behind.
        if (!MusicState.active) stopAndDismiss()
        return START_NOT_STICKY
    }

    /** Swiping the app away from Recents ends playback. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        stopAndDismiss()
        super.onTaskRemoved(rootIntent)
    }

    private fun startTrack(index: Int) {
        val list = MusicState.playlist
        if (list.isEmpty()) {
            // startForegroundService() requires startForeground(), even when stopping at once.
            startForegroundWithNotification()
            stopAndDismiss()
            return
        }
        val safeIndex = index.coerceIn(0, list.lastIndex)
        val entry = list[safeIndex]
        releasePlayer()
        MusicState.index = safeIndex
        MusicState.error = null
        MusicState.positionMs = 0
        MusicState.durationMs = 0
        MusicState.active = true
        // While preparing, isPlaying means "start when ready"; pausing clears it.
        MusicState.isPlaying = requestAudioFocus()
        if (MusicState.isPlaying) {
            resumeAfterFocus = false
            acquireWakeLock()
        }
        session?.isActive = true
        loadMetadata(entry)

        val mp = MediaPlayer()
        player = mp
        mp.setAudioAttributes(audioAttributes())
        mp.setOnPreparedListener { ready ->
            prepared = true
            MusicState.durationMs = ready.duration.coerceAtLeast(0)
            publishMetadata()
            if (MusicState.isPlaying) {
                resumePlayback()
            } else {
                updateSessionState()
                updateNotification()
            }
        }
        mp.setOnSeekCompleteListener { updateSessionState() }
        mp.setOnCompletionListener { skipNext(fromCompletion = true) }
        mp.setOnErrorListener { _, _, _ ->
            playbackFailed()
            true
        }
        updateSessionState()
        startForegroundWithNotification()
        runCatching {
            mp.setDataSource(entry.path)
            mp.prepareAsync()
        }.onFailure { playbackFailed() }
    }

    private fun playbackFailed() {
        releasePlayer()
        stopTicker()
        releaseWakeLock()
        MusicState.isPlaying = false
        MusicState.error = localizedContext(this).getString(R.string.media_playback_error)
        updateSessionState()
        stopForeground(STOP_FOREGROUND_DETACH)
        updateNotification()
    }

    private fun loadMetadata(entry: FileEntry) {
        val fallbackTitle = entry.name.substringBeforeLast('.', entry.name)
        val fallbackArtist = localizedContext(this).getString(R.string.media_unknown_artist)
        var title = fallbackTitle
        var artist = fallbackArtist
        var art: Bitmap? = null
        val retriever = MediaMetadataRetriever()
        runCatching {
            retriever.setDataSource(entry.path)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() }?.let { title = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                ?.takeIf { it.isNotBlank() }?.let { artist = it }
            retriever.embeddedPicture?.let { bytes ->
                art = decodeArt(bytes)
            }
        }
        runCatching { retriever.release() }
        MusicState.title = title
        MusicState.artist = artist
        MusicState.art = art
        publishMetadata()
    }

    /** Cover art scaled down to what the notification and lock screen can show. */
    private fun decodeArt(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_ART_PX) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    /** Sent again once the player is ready, because only then is the duration known. */
    private fun publishMetadata() {
        session?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, MusicState.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, MusicState.artist)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, MusicState.art)
                .putLong(
                    MediaMetadata.METADATA_KEY_DURATION,
                    if (MusicState.durationMs > 0) MusicState.durationMs.toLong() else -1L,
                )
                .build(),
        )
    }

    private fun resumePlayback() {
        val mp = player
        // No player, also after a failed track: load it again.
        if (mp == null) {
            if (MusicState.playlist.isNotEmpty()) startTrack(MusicState.index)
            return
        }
        if (!requestAudioFocus()) return
        resumeAfterFocus = false
        MusicState.isPlaying = true
        acquireWakeLock()
        if (prepared) {
            runCatching { mp.start() }.onFailure {
                playbackFailed()
                return
            }
            startTicker()
        }
        updateSessionState()
        startForegroundWithNotification()
    }

    /**
     * [interrupted] keeps the service in the foreground, so it may start playing
     * again after a call. Any other pause lets the notification be swiped away.
     */
    private fun pausePlayback(interrupted: Boolean = false) {
        if (!interrupted) resumeAfterFocus = false
        if (prepared) {
            player?.let { mp -> runCatching { if (mp.isPlaying) mp.pause() } }
        }
        MusicState.isPlaying = false
        stopTicker()
        releaseWakeLock()
        updateSessionState()
        if (!interrupted) stopForeground(STOP_FOREGROUND_DETACH)
        updateNotification()
    }

    private fun seekTo(posMs: Int) {
        if (!prepared) return
        val clamped = posMs.coerceIn(0, MusicState.durationMs.coerceAtLeast(0))
        runCatching { player?.seekTo(clamped.toLong(), MediaPlayer.SEEK_CLOSEST) }
        MusicState.positionMs = clamped
        updateSessionState()
    }

    private fun skipNext(fromCompletion: Boolean) {
        val list = MusicState.playlist
        if (list.isEmpty()) return
        if (fromCompletion && MusicState.repeatMode == RepeatMode.ONE) {
            seekTo(0)
            resumePlayback()
            return
        }
        val nextIndex = when {
            MusicState.shuffle && list.size > 1 -> {
                val candidates = list.indices.filter { it != MusicState.index }
                candidates.random()
            }
            MusicState.index + 1 < list.size -> MusicState.index + 1
            MusicState.repeatMode == RepeatMode.ALL -> 0
            else -> {
                if (fromCompletion) {
                    MusicState.positionMs = 0
                    pausePlayback()
                    return
                }
                0
            }
        }
        startTrack(nextIndex)
    }

    private fun skipPrevious() {
        val list = MusicState.playlist
        if (list.isEmpty()) return
        if (MusicState.positionMs > 3000) {
            seekTo(0)
            return
        }
        val prevIndex = if (MusicState.index - 1 >= 0) MusicState.index - 1 else list.lastIndex
        startTrack(prevIndex)
    }

    private fun stopAndDismiss() {
        shutDown()
        session?.isActive = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        // A detached (paused) notification is not removed by stopForeground.
        notificationManager.cancel(NOTIFICATION_ID)
        stopSelf()
    }

    /** Releases the player, wake lock and audio focus. Safe to call twice. */
    private fun shutDown() {
        resumeAfterFocus = false
        stopTicker()
        releasePlayer()
        releaseWakeLock()
        abandonAudioFocus()
        MusicState.active = false
        MusicState.isPlaying = false
        MusicState.positionMs = 0
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (MusicState.isPlaying) {
                if (prepared) {
                    val pos = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
                    MusicState.positionMs = pos.coerceAtLeast(0)
                }
                delay(500)
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    private fun updateSessionState() {
        val state = when {
            MusicState.error != null -> PlaybackState.STATE_ERROR
            MusicState.isPlaying && !prepared -> PlaybackState.STATE_BUFFERING
            MusicState.isPlaying -> PlaybackState.STATE_PLAYING
            else -> PlaybackState.STATE_PAUSED
        }
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP
        // Android 13+ builds its media controls from this state, so Close is listed here too.
        val close = PlaybackState.CustomAction.Builder(
            ACTION_STOP,
            localizedContext(this).getString(R.string.action_close),
            R.drawable.ic_close,
        ).build()
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .addCustomAction(close)
                .setState(
                    state,
                    MusicState.positionMs.toLong(),
                    if (state == PlaybackState.STATE_PLAYING) 1f else 0f,
                )
                .build(),
        )
    }

    /** Shows the running player; it never starts or restarts a track. */
    private fun openPlayerIntent(): PendingIntent {
        val open = Intent(this, MediaViewerActivity::class.java)
            .putExtra(MediaViewerActivity.EXTRA_NOW_PLAYING, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this,
            0,
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun buildNotification(): Notification {
        val res = localizedContext(this)

        fun actionPending(code: Int, action: String): PendingIntent =
            PendingIntent.getService(
                this,
                code,
                Intent(this, MediaService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE,
            )

        val playPauseIcon = if (MusicState.isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        val playPauseTitle = res.getString(if (MusicState.isPlaying) R.string.media_pause else R.string.media_play)

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_type_audio)
            .setContentTitle(MusicState.title.ifBlank { res.getString(R.string.category_audio) })
            .setContentText(MusicState.artist)
            .setLargeIcon(MusicState.art)
            .setContentIntent(openPlayerIntent())
            .setDeleteIntent(actionPending(5, ACTION_STOP))
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setOngoing(MusicState.isPlaying || resumeAfterFocus)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(R.drawable.ic_skip_previous, res.getString(R.string.media_prev), actionPending(1, ACTION_PREV)).build())
            .addAction(Notification.Action.Builder(playPauseIcon, playPauseTitle, actionPending(2, ACTION_TOGGLE)).build())
            .addAction(Notification.Action.Builder(R.drawable.ic_skip_next, res.getString(R.string.media_next), actionPending(3, ACTION_NEXT)).build())
            .addAction(Notification.Action.Builder(R.drawable.ic_close, res.getString(R.string.action_close), actionPending(4, ACTION_STOP)).build())
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session?.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2),
            )
        return builder.build()
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        // Android 12+ can refuse this from the background; the notification still updates.
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure { notificationManager.notify(NOTIFICATION_ID, notification) }
    }

    private fun updateNotification() {
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun audioAttributes(): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

    /** One request and one listener for the whole service. False during a call. */
    private fun requestAudioFocus(): Boolean {
        val request = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes())
            .setOnAudioFocusChangeListener(focusListener)
            .build()
            .also { focusRequest = it }
        return audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        focusRequest = null
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "files:music")
            .apply { acquire(4 * 60 * 60 * 1000L) }
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
    }

    private fun releasePlayer() {
        player?.let { mp ->
            runCatching { mp.stop() }
            runCatching { mp.release() }
        }
        player = null
        prepared = false
    }

    override fun onDestroy() {
        unregisterReceiver(noisyReceiver)
        shutDown()
        notificationManager.cancel(NOTIFICATION_ID)
        session?.release()
        session = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "media_playback"
        const val NOTIFICATION_ID = 10
        const val ACTION_PLAY_AT = "play_at"
        const val ACTION_TOGGLE = "toggle"
        const val ACTION_NEXT = "next"
        const val ACTION_PREV = "prev"
        const val ACTION_SEEK = "seek"
        const val ACTION_STOP = "stop"
        const val ACTION_REFRESH = "refresh"
        const val EXTRA_INDEX = "index"
        const val EXTRA_POSITION = "position"
        private const val MAX_ART_PX = 512

        fun playAt(context: Context, index: Int) {
            val intent = Intent(context, MediaService::class.java)
                .setAction(ACTION_PLAY_AT)
                .putExtra(EXTRA_INDEX, index)
            // Refused only if the app has already left the screen; then nothing plays.
            runCatching { context.startForegroundService(intent) }
        }

        fun sendAction(context: Context, action: String) {
            context.startService(Intent(context, MediaService::class.java).setAction(action))
        }

        fun seek(context: Context, positionMs: Int) {
            context.startService(
                Intent(context, MediaService::class.java)
                    .setAction(ACTION_SEEK)
                    .putExtra(EXTRA_POSITION, positionMs),
            )
        }
    }
}
