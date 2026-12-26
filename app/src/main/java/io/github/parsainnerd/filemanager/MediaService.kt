package io.github.parsainnerd.filemanager

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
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
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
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
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY_AT -> {
                val targetIndex = intent.getIntExtra(EXTRA_INDEX, MusicState.index)
                startTrack(targetIndex)
            }
            ACTION_TOGGLE -> if (MusicState.isPlaying) pausePlayback() else resumePlayback()
            ACTION_NEXT -> skipNext(fromCompletion = false)
            ACTION_PREV -> skipPrevious()
            ACTION_SEEK -> seekTo(intent.getIntExtra(EXTRA_POSITION, 0))
            ACTION_STOP -> stopAndDismiss()
            ACTION_REFRESH -> updateNotification()
        }
        return START_NOT_STICKY
    }

    private fun startTrack(index: Int) {
        val list = MusicState.playlist
        if (list.isEmpty()) {
            stopAndDismiss()
            return
        }
        val safeIndex = index.coerceIn(0, list.lastIndex)
        val entry = list[safeIndex]
        MusicState.index = safeIndex
        MusicState.error = null
        MusicState.positionMs = 0
        MusicState.durationMs = 0
        loadMetadata(entry)
        requestAudioFocus()
        acquireWakeLock()

        releasePlayer()
        val mp = MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build(),
            )
            setOnPreparedListener { ready ->
                MusicState.durationMs = ready.duration.coerceAtLeast(0)
                ready.start()
                MusicState.isPlaying = true
                updateSessionState()
                startForegroundWithNotification()
                startTicker()
            }
            setOnCompletionListener { skipNext(fromCompletion = true) }
            setOnErrorListener { _, _, _ ->
                MusicState.isPlaying = false
                MusicState.error = localizedContext(this@MediaService)
                    .getString(R.string.media_playback_error)
                updateSessionState()
                updateNotification()
                true
            }
        }
        player = mp
        runCatching {
            mp.setDataSource(entry.path)
            mp.prepareAsync()
        }.onFailure {
            MusicState.isPlaying = false
            MusicState.error = localizedContext(this).getString(R.string.media_playback_error)
            updateSessionState()
            updateNotification()
        }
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
                art = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }
        runCatching { retriever.release() }
        MusicState.title = title
        MusicState.artist = artist
        MusicState.art = art
        session?.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                .build(),
        )
    }

    private fun resumePlayback() {
        val mp = player ?: run {
            if (MusicState.playlist.isNotEmpty()) startTrack(MusicState.index)
            return
        }
        requestAudioFocus()
        acquireWakeLock()
        runCatching {
            mp.start()
            MusicState.isPlaying = true
            updateSessionState()
            startForegroundWithNotification()
            startTicker()
        }
    }

    private fun pausePlayback() {
        player?.let { mp ->
            if (runCatching { mp.isPlaying }.getOrDefault(false)) {
                runCatching { mp.pause() }
            }
        }
        MusicState.isPlaying = false
        stopTicker()
        releaseWakeLock()
        updateSessionState()
        updateNotification()
    }

    private fun seekTo(posMs: Int) {
        val clamped = posMs.coerceIn(0, MusicState.durationMs.coerceAtLeast(0))
        runCatching { player?.seekTo(clamped) }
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
                    MusicState.isPlaying = false
                    MusicState.positionMs = 0
                    stopTicker()
                    releaseWakeLock()
                    updateSessionState()
                    updateNotification()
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
        stopTicker()
        releasePlayer()
        releaseWakeLock()
        abandonAudioFocus()
        MusicState.isPlaying = false
        MusicState.positionMs = 0
        updateSessionState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (MusicState.isPlaying) {
                val pos = runCatching { player?.currentPosition ?: 0 }.getOrDefault(0)
                MusicState.positionMs = pos.coerceAtLeast(0)
                delay(500)
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    private fun updateSessionState() {
        val state = if (MusicState.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP
        session?.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(state, MusicState.positionMs.toLong(), if (MusicState.isPlaying) 1f else 0f)
                .build(),
        )
    }

    private fun buildNotification(): Notification {
        val res = localizedContext(this)
        val openIntent = Intent(this, MediaViewerActivity::class.java)
            .putExtra(MediaViewerActivity.EXTRA_KIND, MediaKind.AUDIO.name)
            .putExtra(MediaViewerActivity.EXTRA_PATH, MusicState.current?.path.orEmpty())
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val contentIntent = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE)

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
            .setContentIntent(contentIntent)
            .setOngoing(MusicState.isPlaying)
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
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification() {
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun requestAudioFocus() {
        val listener = AudioManager.OnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                -> pausePlayback()
                AudioManager.AUDIOFOCUS_GAIN -> resumePlayback()
            }
        }
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener(listener)
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)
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
    }

    override fun onDestroy() {
        stopTicker()
        releasePlayer()
        releaseWakeLock()
        abandonAudioFocus()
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

        fun playAt(context: Context, index: Int) {
            val intent = Intent(context, MediaService::class.java)
                .setAction(ACTION_PLAY_AT)
                .putExtra(EXTRA_INDEX, index)
            context.startForegroundService(intent)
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
