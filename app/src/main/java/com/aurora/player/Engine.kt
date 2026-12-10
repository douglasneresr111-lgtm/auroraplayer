package com.aurora.player

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import android.media.audiofx.Visualizer
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln

/** Motor de áudio nativo: MediaPlayer + efeitos do Android + MediaSession (Bluetooth/notificação). */
object Engine {
    lateinit var app: Context
    @Volatile var started = false
    @Volatile var shown = false
    @Volatile var cur = -1L
    private val h = Handler(Looper.getMainLooper())
    private var mp: MediaPlayer? = null
    private var sid = 0
    private var session: MediaSession? = null
    private var eq: Equalizer? = null
    private var bb: BassBoost? = null
    private var vz: Virtualizer? = null
    private var le: LoudnessEnhancer? = null
    private var viz: Visualizer? = null
    private var vizTry = 0L
    private val fb = ByteArray(256)
    private var title = ""
    private var artist = ""
    private var art: Bitmap? = null
    @Volatile private var artB64 = ""
    private var queue = LongArray(0)
    private var shuffle = false
    private var rep = 0
    private var gains = DoubleArray(5)
    private var bass = 0.0
    private var virt = 0.0
    private var loud = 0.0
    private var afReq: AudioFocusRequest? = null
    private val F = doubleArrayOf(60.0, 230.0, 910.0, 3000.0, 14000.0)

    fun init(c: Context) {
        if (this::app.isInitialized) return
        app = c.applicationContext
        sid = (app.getSystemService(Context.AUDIO_SERVICE) as AudioManager).generateAudioSessionId()
        (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(NotificationChannel("play", "Reprodução", NotificationManager.IMPORTANCE_LOW))
        session = MediaSession(app, "AuroraPlayer").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { doResume() }
                override fun onPause() { doPause() }
                override fun onStop() { doPause() }
                override fun onSkipToNext() { doNext(false) }
                override fun onSkipToPrevious() { doPrev() }
                override fun onSeekTo(pos: Long) { doSeek(pos.toInt()) }
            })
            isActive = true
        }
        try { eq = Equalizer(0, sid) } catch (e: Throwable) { }
        try { bb = BassBoost(0, sid) } catch (e: Throwable) { }
        try { vz = Virtualizer(0, sid) } catch (e: Throwable) { }
        try { le = LoudnessEnhancer(sid) } catch (e: Throwable) { }
        applyFx()
    }

    // ---------- comandos vindos da página (qualquer thread) ----------
    fun play(id: Long, pos: Int, auto: Boolean) { h.post { doPlay(id, pos, auto) } }
    fun toggle() { h.post { if (isPlaying()) doPause() else doResume() } }
    fun next() { h.post { doNext(false) } }
    fun prev() { h.post { doPrev() } }
    fun seek(ms: Int) { h.post { doSeek(ms) } }
    fun setQueue(ids: LongArray, s: Boolean, r: Int) { queue = ids; shuffle = s; rep = r }
    fun setMode(s: Boolean, r: Int) { shuffle = s; rep = r }
    fun setFx(g: DoubleArray, b: Double, v: Double, l: Double) { gains = g; bass = b; virt = v; loud = l; h.post { applyFx() } }
    fun art(id: Long): String = if (id == cur) artB64 else ""
    fun isPlaying(): Boolean = try { mp?.isPlaying == true } catch (e: Exception) { false }

    fun state(): String {
        var pos = 0
        var dur = 0
        try { mp?.let { pos = it.currentPosition; dur = it.duration } } catch (e: Exception) { }
        return JSONObject().put("id", cur).put("playing", isPlaying()).put("pos", pos).put("dur", dur)
            .put("shuf", shuffle).put("rep", rep).toString()
    }

    /** Espectro para a página: 128 caracteres (valor + 32). */
    fun fft(): String {
        if (viz == null && System.currentTimeMillis() - vizTry > 3000) {
            vizTry = System.currentTimeMillis()
            if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                try { viz = Visualizer(sid).apply { setCaptureSize(256); setEnabled(true) } } catch (e: Throwable) { }
            }
        }
        val v = viz ?: return ""
        return try {
            v.getFft(fb)
            val o = CharArray(128)
            o[0] = (minOf(255, abs(fb[0].toInt()) * 2) + 32).toChar()
            for (k in 1 until 128) {
                val m = hypot(fb[2 * k].toDouble(), fb[2 * k + 1].toDouble())
                o[k] = (minOf(255, (m * 3).toInt()) + 32).toChar()
            }
            String(o)
        } catch (e: Throwable) { "" }
    }

    // ---------- lógica (thread principal) ----------
    private fun doPlay(id: Long, pos: Int, auto: Boolean) {
        try {
            val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
            try { mp?.release() } catch (e: Exception) { }
            val p = MediaPlayer()
            p.setAudioSessionId(sid)
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            p.setDataSource(app, uri)
            p.prepare()
            if (pos > 0) p.seekTo(pos)
            p.setOnCompletionListener { doNext(true) }
            p.setOnErrorListener { _, _, _ -> update(); true }
            mp = p
            cur = id
            loadMeta(id, uri)
            if (auto && focus()) p.start()
            update()
        } catch (e: Exception) { update() }
    }

    private fun doResume() {
        val p = mp ?: return
        if (focus()) { try { p.start() } catch (e: Exception) { }; update() }
    }

    private fun doPause() { try { mp?.pause() } catch (e: Exception) { }; update() }

    private fun doSeek(ms: Int) { try { mp?.seekTo(ms) } catch (e: Exception) { }; update() }

    private fun doNext(auto: Boolean) {
        if (queue.isEmpty()) return
        if (auto && rep == 2) { doPlay(cur, 0, true); return }
        val i = queue.indexOf(cur)
        val n = when {
            shuffle -> queue[queue.indices.random()]
            i + 1 < queue.size -> queue[i + 1]
            auto && rep == 0 -> { doPause(); try { mp?.seekTo(0) } catch (e: Exception) { }; return }
            else -> queue[0]
        }
        doPlay(n, 0, true)
    }

    private fun doPrev() {
        if (queue.isEmpty()) return
        val pos = try { mp?.currentPosition ?: 0 } catch (e: Exception) { 0 }
        if (pos > 3000) { doSeek(0); return }
        val i = maxOf(0, queue.indexOf(cur))
        doPlay(queue[(i - 1 + queue.size) % queue.size], 0, true)
    }

    private fun focus(): Boolean {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (afReq == null) {
            afReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setOnAudioFocusChangeListener { c ->
                    if (c == AudioManager.AUDIOFOCUS_LOSS || c == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) h.post { doPause() }
                }.build()
        }
        return am.requestAudioFocus(afReq!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun startSvc() {
        if (!started) app.startForegroundService(Intent(app, PlayerService::class.java))
    }

    private fun loadMeta(id: Long, uri: android.net.Uri) {
        title = "?"; artist = "Desconhecido"; art = null; artB64 = ""
        try {
            app.contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST),
                MediaStore.Audio.Media._ID + "=?", arrayOf(id.toString()), null)?.use { c ->
                if (c.moveToFirst()) {
                    title = c.getString(0) ?: "?"
                    artist = c.getString(1)?.takeIf { it != "<unknown>" } ?: "Desconhecido"
                }
            }
        } catch (e: Exception) { }
        if (artist == "Desconhecido" && title.contains(" - ")) {
            val p = title.split(" - "); artist = p[0]; title = p.drop(1).joinToString(" - ")
        }
        var bmp: Bitmap? = null
        try {
            val r = MediaMetadataRetriever()
            r.setDataSource(app, uri)
            val pic = r.embeddedPicture
            if (pic != null) bmp = BitmapFactory.decodeByteArray(pic, 0, pic.size)
            r.release()
        } catch (e: Exception) { }
        if (bmp == null && Build.VERSION.SDK_INT >= 29) {
            try { bmp = app.contentResolver.loadThumbnail(uri, Size(512, 512), null) } catch (e: Exception) { }
        }
        val b = bmp
        if (b != null) {
            val k = 512f / maxOf(b.width, b.height)
            val sb = if (k < 1f) Bitmap.createScaledBitmap(b, (b.width * k).toInt(), (b.height * k).toInt(), true) else b
            art = sb
            val o = ByteArrayOutputStream()
            sb.compress(Bitmap.CompressFormat.JPEG, 85, o)
            artB64 = "data:image/jpeg;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)
        }
        val mb = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, (try { mp?.duration ?: 0 } catch (e: Exception) { 0 }).toLong())
        art?.let { mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        session?.setMetadata(mb.build())
    }

    /** Efeitos ficam DESLIGADOS (som original) até você mexer no equalizador. */
    private fun applyFx() {
        val eqOn = bass > 0.0 || gains.any { it != 0.0 }
        val head = maxOf(0.0, gains.maxOrNull() ?: 0.0) + bass * 9
        try {
            eq?.let { e ->
                if (eqOn) {
                    val r = e.bandLevelRange
                    for (b in 0 until e.numberOfBands.toInt()) {
                        val f = e.getCenterFreq(b.toShort()) / 1000.0
                        var j = 0
                        var best = 1e9
                        for (k in F.indices) { val d = abs(ln(f / F[k])); if (d < best) { best = d; j = k } }
                        var g = gains[j]
                        if (f < 150) g += bass * 9 else if (f < 500) g += bass * 4
                        e.setBandLevel(b.toShort(), (g * 100).toInt().coerceIn(r[0].toInt(), r[1].toInt()).toShort())
                    }
                }
                e.setEnabled(eqOn)
            }
        } catch (x: Throwable) { }
        try { bb?.let { if (bass > 0.0) it.setStrength((bass * 1000).toInt().toShort()); it.setEnabled(bass > 0.0) } } catch (x: Throwable) { }
        try { vz?.let { if (virt > 0.0) it.setStrength((virt * 1000).toInt().toShort()); it.setEnabled(virt > 0.0) } } catch (x: Throwable) { }
        try {
            le?.let {
                val on = loud > 0.0 || head > 0.0
                if (on) it.setTargetGain(((loud * 12 - head * 0.4) * 100).toInt())
                it.setEnabled(on)
            }
        } catch (x: Throwable) { }
    }

    // ---------- sessão de mídia e notificação ----------
    private fun update() {
        val pl = isPlaying()
        val pos = try { mp?.currentPosition ?: 0 } catch (e: Exception) { 0 }
        session?.setPlaybackState(PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO)
            .setState(if (pl) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, pos.toLong(), if (pl) 1f else 0f)
            .build())
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        session?.isActive = pl
        if (pl) {
            shown = true
            if (!started) startSvc() else nm.notify(1, notif())
        } else {
            // Pausou/parou: remove a notificação em vez de republicá-la.
            shown = false
            if (started) PlayerService.inst?.demote() else nm.cancel(1)
        }
    }

    fun notif(): Notification {
        val pl = isPlaying()
        fun act(icon: Int, label: String, a: String) = Notification.Action.Builder(
            Icon.createWithResource(app, icon), label,
            PendingIntent.getService(app, a.hashCode(), Intent(app, PlayerService::class.java).setAction(a),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
        val tap = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(app, "play")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (title.isEmpty()) "Aurora Player" else title)
            .setContentText(artist)
            .setLargeIcon(art)
            .setContentIntent(tap)
            .setOngoing(pl)
            .setDeleteIntent(PendingIntent.getService(app, 99, Intent(app, PlayerService::class.java).setAction("dismiss"),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(act(android.R.drawable.ic_media_previous, "Anterior", "prev"))
            .addAction(if (pl) act(android.R.drawable.ic_media_pause, "Pausar", "pause") else act(android.R.drawable.ic_media_play, "Tocar", "play"))
            .addAction(act(android.R.drawable.ic_media_next, "Próxima", "next"))
            .setStyle(Notification.MediaStyle().setMediaSession(session!!.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
    }

    /** Fecha tudo: usado quando o app é removido dos recentes sem estar tocando. */
    fun shutdown() {
        h.post {
            try { mp?.release() } catch (e: Exception) { }
            mp = null; cur = -1L; shown = false; started = false
            (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(1)
        }
    }

    // ações vindas dos botões da notificação
    fun cmd(a: String?) {
        when (a) {
            "play" -> h.post { doResume() }
            "pause" -> h.post { doPause() }
            "next" -> next()
            "prev" -> prev()
            "dismiss" -> h.post {
                shown = false
                (app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(1)
                session?.isActive = false
                if (!isPlaying()) PlayerService.inst?.demote()
            }
        }
    }
}
