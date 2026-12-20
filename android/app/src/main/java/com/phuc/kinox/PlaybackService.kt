package com.phuc.kinox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder

/** Điều khiển phát nền: MediaSession cho tai nghe/màn hình khóa + foreground service. */
object PlaybackControl {
    interface Handler {
        fun onPlayPause()
        fun onPlay()
        fun onPause()
        fun onSeekBy(seconds: Double)
        fun onSeekTo(seconds: Double)
    }
    @Volatile var handler: Handler? = null
    @Volatile var title: String = "KinoX"
    @Volatile var playing: Boolean = false
    @Volatile var positionSec: Double = 0.0
    @Volatile var durationSec: Double = 0.0

    private var lastSentAt = 0L
    private var lastSentPlaying: Boolean? = null
    fun update(context: Context, title: String, playing: Boolean, pos: Double, dur: Double) {
        if (title.isNotBlank()) this.title = title
        this.playing = playing; positionSec = pos; if (dur > 0) durationSec = dur
        val now = System.currentTimeMillis()
        if (lastSentPlaying == playing && now - lastSentAt < 5000) return
        lastSentAt = now; lastSentPlaying = playing
        try {
            val intent = Intent(context, PlaybackService::class.java).setAction(PlaybackService.ACTION_UPDATE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        } catch (_: Throwable) { /* Android 14+ chặn FGS từ nền: bỏ qua, không crash */ }
    }
    fun stop(context: Context) {
        handler = null; playing = false
        try { context.stopService(Intent(context, PlaybackService::class.java)) } catch (_: Throwable) { }
    }
}

class PlaybackService : Service() {
    companion object {
        const val ACTION_UPDATE = "com.phuc.kinox.PLAYBACK_UPDATE"
        const val ACTION_TOGGLE = "com.phuc.kinox.PLAYBACK_TOGGLE"
        const val ACTION_FWD = "com.phuc.kinox.PLAYBACK_FWD"
        const val ACTION_BACK = "com.phuc.kinox.PLAYBACK_BACK"
        private const val CHANNEL = "kinox_playback"
        private const val NOTIF_ID = 341
    }
    private var session: MediaSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        try {
            val nm = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Phát nền KinoX", NotificationManager.IMPORTANCE_LOW))
            }
            session = MediaSession(this, "KinoX").apply {
                setCallback(object : MediaSession.Callback() {
                    override fun onPlay() { PlaybackControl.handler?.onPlay() }
                    override fun onPause() { PlaybackControl.handler?.onPause() }
                    override fun onSkipToNext() { PlaybackControl.handler?.onSeekBy(10.0) }
                    override fun onSkipToPrevious() { PlaybackControl.handler?.onSeekBy(-10.0) }
                    override fun onFastForward() { PlaybackControl.handler?.onSeekBy(10.0) }
                    override fun onRewind() { PlaybackControl.handler?.onSeekBy(-10.0) }
                    override fun onSeekTo(pos: Long) { PlaybackControl.handler?.onSeekTo(pos / 1000.0) }
                    override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                        @Suppress("DEPRECATION")
                        val event: android.view.KeyEvent? = if (Build.VERSION.SDK_INT >= 33)
                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent::class.java)
                        else mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                        if (event?.action == android.view.KeyEvent.ACTION_DOWN) {
                            when (event.keyCode) {
                                android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> PlaybackControl.handler?.onPlay()
                                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> PlaybackControl.handler?.onPause()
                                android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                                android.view.KeyEvent.KEYCODE_HEADSETHOOK -> PlaybackControl.handler?.onPlayPause()
                                android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> PlaybackControl.handler?.onSeekBy(10.0)
                                android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> PlaybackControl.handler?.onSeekBy(-10.0)
                                else -> return super.onMediaButtonEvent(mediaButtonIntent)
                            }
                            return true
                        }
                        return super.onMediaButtonEvent(mediaButtonIntent)
                    }
                })
                isActive = true
            }
        } catch (_: Throwable) { }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> PlaybackControl.handler?.onPlayPause()
            ACTION_FWD -> PlaybackControl.handler?.onSeekBy(10.0)
            ACTION_BACK -> PlaybackControl.handler?.onSeekBy(-10.0)
        }
        updateSession()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else startForeground(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {
            try { startForeground(NOTIF_ID, buildNotification()) } catch (_: Throwable) { }
        }
        return START_STICKY
    }

    private fun updateSession() {
        try {
            session?.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, PlaybackControl.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "KinoX")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, (PlaybackControl.durationSec * 1000).toLong())
                .build())
            val state = if (PlaybackControl.playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
            session?.setPlaybackState(PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND or
                    PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .setState(state, (PlaybackControl.positionSec * 1000).toLong(), 1f)
                .build())
        } catch (_: Throwable) { }
    }

    private fun actionIntent(action: String, code: Int): PendingIntent {
        val intent = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(this, code, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return builder
            .setContentTitle(PlaybackControl.title)
            .setContentText(if (PlaybackControl.playing) "Đang phát • KinoX" else "Tạm dừng • KinoX")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(PlaybackControl.playing)
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_media_rew, "-10s", actionIntent(ACTION_BACK, 1)).build())
            .addAction(Notification.Action.Builder(
                if (PlaybackControl.playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                if (PlaybackControl.playing) "Tạm dừng" else "Phát", actionIntent(ACTION_TOGGLE, 2)).build())
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_media_ff, "+10s", actionIntent(ACTION_FWD, 3)).build())
            .setStyle(Notification.MediaStyle().setMediaSession(session?.sessionToken)
                .setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    override fun onDestroy() {
        try { session?.isActive = false; session?.release() } catch (_: Throwable) { }
        super.onDestroy()
    }
}
