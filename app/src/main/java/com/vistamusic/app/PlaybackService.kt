package com.vistamusic.app

import android.app.PendingIntent
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.SharedPreferences
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.net.URL

/**
 * The only owner of ExoPlayer. Survives the UI being backgrounded and publishes
 * a real system media session to Android notifications and the lock screen.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    companion object {
        const val PLAY_QUEUE = "com.vistamusic.app.PLAY_QUEUE"
        const val NEXT = "com.vistamusic.app.NEXT"
        const val PREVIOUS = "com.vistamusic.app.PREVIOUS"
        const val TOGGLE_FAVORITE = "com.vistamusic.app.TOGGLE_FAVORITE"
        const val QUEUE_JSON = "queue_json"
        const val QUEUE_INDEX = "queue_index"
        const val SONG_JSON = "vistamusic_song_json"
        const val AUDIO_FAILURE = "com.vistamusic.app.AUDIO_FAILURE"
        const val RETRY = "com.vistamusic.app.RETRY"
    }

    private lateinit var playback: ExoPlayer
    private var session: MediaSession? = null
    private val playbackScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
        CoroutineExceptionHandler { _, error ->
            android.util.Log.e("VistaMusicMedia", "Playback task failed", error)
            changing = false
            if (::playback.isInitialized) reportAudioFailure("Não foi possível iniciar o áudio. Tenta novamente.")
        })
    private val taste by lazy {
        LocalTaste(getSharedPreferences("vistamusic", MODE_PRIVATE))
    }
    private val catalog = LibraryCatalog()
    private var queue: List<Song> = emptyList()
    private var index = 0
    private var serial = 0
    private var changing = false
    private var providerIndex = 0
    private var currentArtJob: Job? = null
    private var currentLoadJob: Job? = null
    private lateinit var notificationManager: NotificationManager
    private lateinit var backwardButton: CommandButton
    private lateinit var forwardButton: CommandButton
    private lateinit var favoritePrefs: SharedPreferences
    private val favoritesChangeListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "favorites" && ::playback.isInitialized) {
                refreshMediaButtons()
            }
        }

    private fun activeSong(): Song? {
        val json = playback.currentMediaItem?.mediaMetadata?.extras
            ?.getString(SONG_JSON).orEmpty()
        return runCatching { Song.fromJson(org.json.JSONObject(json)) }
            .getOrNull() ?: queue.getOrNull(index)
    }

    private fun storedFavorites(): List<Song> {
        val raw = runCatching { favoritePrefs.getString("favorites", "[]") }.getOrNull().orEmpty()
        val array = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        return (0 until array.length()).mapNotNull { i ->
            array.optJSONObject(i)?.let { obj ->
                runCatching { Song.fromJson(obj) }.getOrNull()
            }
        }
    }

    private fun isLiked(song: Song): Boolean =
        storedFavorites().any { it.id == song.id }

    private fun toggleFavorite() {
        val song = activeSong() ?: return
        val liked = storedFavorites()
        val changed = if (liked.any { it.id == song.id })
            liked.filterNot { it.id == song.id }
        else listOf(song) + liked
        val array = JSONArray()
        changed.forEach { array.put(it.toJson()) }
        favoritePrefs.edit().putString("favorites", array.toString()).apply()
        refreshMediaButtons()
    }

    private fun heartButton(): CommandButton {
        val liked = if (::favoritePrefs.isInitialized)
            activeSong()?.let(::isLiked) == true else false
        return CommandButton.Builder(
            if (liked) CommandButton.ICON_HEART_FILLED
            else CommandButton.ICON_HEART_UNFILLED
        )
            .setDisplayName(if (liked) "Remover dos favoritos" else "Curtir música")
            .setSessionCommand(SessionCommand(TOGGLE_FAVORITE, Bundle.EMPTY))
            .build()
    }

    private fun refreshMediaButtons() {
        val currentSession = session ?: return
        if (!::backwardButton.isInitialized || !::forwardButton.isInitialized) return
        val buttons = listOf(backwardButton, forwardButton, heartButton())
        currentSession.setMediaButtonPreferences(buttons)
        currentSession.setCustomLayout(buttons)
    }

    private fun activityIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("OPEN_CURRENT_PLAYER", true)
        }
        return PendingIntent.getActivity(this, 80, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        // Cancel the legacy second card created by v0.13/v0.14 on app update.
        // From now on only Media3 owns the one foreground playback notification.
        notificationManager.cancel(1337)
        favoritePrefs = getSharedPreferences("vistamusic", MODE_PRIVATE)
        favoritePrefs.registerOnSharedPreferenceChangeListener(favoritesChangeListener)
        val channel = NotificationChannel(
            "vistamusic_media_v15", "Leitor de música VistaMusic",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Controlos de reprodução do VistaMusic"
            lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setChannelId("vistamusic_media_v15").build()
        )
        playback = ExoPlayer.Builder(this).build().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setUsage(C.USAGE_MEDIA)
                    .build(), true
            )
            setHandleAudioBecomingNoisy(true)
            addListener(object : Player.Listener {
                override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                    android.util.Log.w("VistaMusicMedia", "Player error: " + error.errorCodeName)
                    if (changing) return
                    val ticket = serial
                    val requested = queue.getOrNull(index)
                    if (requested != null && providerIndex + 1 < providers(requested).size) {
                        providerIndex++
                        playbackScope.launch {
                            delay(300)
                            if (ticket == serial) loadCurrent(retry = true)
                        }
                    } else {
                        reportAudioFailure("Falha na reprodução (" + error.errorCodeName + "). Tenta novamente.")
                    }
                }
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_ENDED && !changing) {
                        queue.getOrNull(index)?.let { taste.add(it, "complete") }
                        playNext(fromCompletion = true)
                    }
                }
            })
        }

        val pendingIntent = activityIntent()
        backwardButton = CommandButton.Builder(CommandButton.ICON_PREVIOUS)
            .setDisplayName("Anterior")
            .setSessionCommand(SessionCommand(PREVIOUS, Bundle.EMPTY))
            .build()
        forwardButton = CommandButton.Builder(CommandButton.ICON_NEXT)
            .setDisplayName("Próxima")
            .setSessionCommand(SessionCommand(NEXT, Bundle.EMPTY))
            .build()

        session = MediaSession.Builder(this, playback)
            .setSessionActivity(pendingIntent)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    val commands =
                        MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                            .add(SessionCommand(PLAY_QUEUE, Bundle.EMPTY))
                            .add(SessionCommand(NEXT, Bundle.EMPTY))
                            .add(SessionCommand(PREVIOUS, Bundle.EMPTY))
                            .add(SessionCommand(TOGGLE_FAVORITE, Bundle.EMPTY))
                            .add(SessionCommand(RETRY, Bundle.EMPTY))
                            .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(mediaSession)
                        .setAvailableSessionCommands(commands)
                        .build()
                }

                override fun onMediaButtonEvent(
                    mediaSession: MediaSession,
                    controllerInfo: MediaSession.ControllerInfo,
                    intent: Intent
                ): Boolean {
                    val event = if (android.os.Build.VERSION.SDK_INT >= 33) {
                        intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    }
                    if (event?.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) {
                        return false
                    }
                    return when (event.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_NEXT -> {
                            playNext(false)
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                            playPrevious()
                            true
                        }
                        else -> false
                    }
                }

                override fun onCustomCommand(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle
                ): ListenableFuture<SessionResult> {
                    when (customCommand.customAction) {
                        PLAY_QUEUE -> {
                            val raw = args.getString(QUEUE_JSON).orEmpty()
                            val incoming = runCatching {
                                val array = JSONArray(raw)
                                (0 until array.length()).mapNotNull { pos ->
                                    array.optJSONObject(pos)?.let { Song.fromJson(it) }
                                }
                            }.getOrDefault(emptyList())
                            if (incoming.isNotEmpty()) {
                                queue = incoming.take(200)
                                index = args.getInt(QUEUE_INDEX, 0).coerceIn(queue.indices)
                                loadCurrent()
                            }
                        }
                        NEXT -> playNext(fromCompletion = false)
                        PREVIOUS -> playPrevious()
                        TOGGLE_FAVORITE -> toggleFavorite()
                        RETRY -> loadCurrent()
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            })
            .setCustomLayout(listOf(backwardButton, forwardButton, heartButton()))
            .setMediaButtonPreferences(listOf(backwardButton, forwardButton, heartButton()))
            .build()
        refreshMediaButtons()
    }

    private fun fallbackArt(song: Song): ByteArray {
        val size = 384
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val tones = arrayOf(
            intArrayOf(0xFF315A56.toInt(), 0xFF172E42.toInt()),
            intArrayOf(0xFF565078.toInt(), 0xFF2E2B42.toInt()),
            intArrayOf(0xFF6B515D.toInt(), 0xFF34253E.toInt())
        )[kotlin.math.abs(song.id.hashCode().toLong() % 3).toInt()]
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, size.toFloat(), size.toFloat(),
                tones[0], tones[1], Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        paint.shader = null
        paint.color = Color.WHITE
        paint.alpha = 180
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 164f
        canvas.drawText("♪", size / 2f, size / 2f + 55f, paint)
        val output = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 95, output)
        bitmap.recycle()
        return output.toByteArray()
    }

    private fun metadata(song: Song, artwork: ByteArray? = null): MediaMetadata {
        val builder = MediaMetadata.Builder()
            .setTitle(LyricsApi.cleanTitle(song.title, song.artist))
            .setArtist(song.artist)
            .setAlbumArtist(song.artist)
            .setIsPlayable(true)
            .setExtras(Bundle().apply { putString(SONG_JSON, song.toJson().toString()) })
        if (artwork != null) builder.setArtworkData(artwork, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        return builder.build()
    }

    private suspend fun artworkBytes(song: Song): ByteArray = withContext(Dispatchers.IO) {
        val url = runCatching { AlbumArtwork.resolve(song) }.getOrDefault("")
        if (url.isBlank() || !url.startsWith("https://")) return@withContext fallbackArt(song)
        runCatching {
            val connection = URL(url).openConnection()
            connection.connectTimeout = 5000
            connection.readTimeout = 6500
            val limit = 4 * 1024 * 1024
            if (connection.contentLength > limit) return@runCatching fallbackArt(song)
            val data = connection.getInputStream().use { input ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > limit) return@runCatching fallbackArt(song)
                    out.write(buffer, 0, count)
                }
                out.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
                return@runCatching fallbackArt(song)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 880) sample *= 2
            val original = BitmapFactory.decodeByteArray(data, 0, data.size,
                BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return@runCatching fallbackArt(song)
            val scaled = Bitmap.createScaledBitmap(original, 440, 440, true)
            val output = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, output)
            if (scaled != original) scaled.recycle()
            original.recycle()
            output.toByteArray()
        }.getOrElse { fallbackArt(song) }
    }

    private fun reportAudioFailure(message: String) {
        playback.pause()
        session?.broadcastCustomCommand(SessionCommand(AUDIO_FAILURE, Bundle.EMPTY),
            Bundle().apply { putString("message", message) })
    }

    private fun jamendoClientId(): String =
        runCatching { favoritePrefs.getString("jamendo", "").orEmpty() }.getOrDefault("")

    private fun providers(song: Song) = AudioSources.order(song, jamendoClientId().isNotBlank())

    private fun loadCurrent(retry: Boolean = false) {
        val requested = queue.getOrNull(index) ?: return
        if (!retry) providerIndex = 0
        serial += 1
        val ticket = serial
        currentArtJob?.cancel()
        currentLoadJob?.cancel()
        changing = true
        // Never feed ExoPlayer a fake localhost URL. Stop the old source
        // before resolution so a previous READY timeline cannot load it.
        playback.stop()
        playback.clearMediaItems()
        playback.playWhenReady = true
        changing = false

        currentLoadJob = playbackScope.launch {
            try {
                val song = requested
                val stages = providers(song)
                var resolved: ResolvedAudio? = null
                while (providerIndex < stages.size) {
                    if (ticket != serial) return@launch
                    val provider = stages[providerIndex]
                    try {
                        resolved = AudioSources.resolve(song, provider, jamendoClientId())
                        break
                    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                        android.util.Log.w("VistaMusicMedia", "Provider timeout: " + provider)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        android.util.Log.w("VistaMusicMedia", "Provider failed: " + provider + " / " + e.javaClass.simpleName)
                    }
                    if (ticket != serial) return@launch
                    providerIndex++
                }
                if (ticket != serial) return@launch
                val selected = resolved ?: error("No available audio provider")
                val source = selected.url
                android.util.Log.i("VistaMusicMedia", "Selected audio provider: " + selected.provider)
                val ready = MediaItem.Builder().setMediaId(song.id).setUri(source)
                    .setMediaMetadata(metadata(song, fallbackArt(song))).build()
                val resume = playback.playWhenReady
                changing = true
                try {
                    playback.setMediaItem(ready)
                    refreshMediaButtons()
                    playback.prepare()
                    playback.playWhenReady = resume
                } finally { changing = false }
                taste.add(song, "play")
                currentArtJob = playbackScope.launch {
                    val art = runCatching { artworkBytes(song) }.getOrNull()
                    if (ticket == serial && art != null && playback.mediaItemCount > 0) {
                        val current = playback.currentMediaItem ?: return@launch
                        playback.replaceMediaItem(0, current.buildUpon()
                            .setMediaMetadata(metadata(song, art)).build())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (ticket == serial) {
                    android.util.Log.w("VistaMusicMedia", "Audio resolution failed: " + e.javaClass.simpleName)
                    reportAudioFailure("Não foi possível obter uma fonte de áudio válida. Verifica a ligação e tenta novamente.")
                }
            }
        }
    }

    private fun playPrevious() {
        if (playback.currentPosition > 3500L) {
            playback.seekTo(0)
            return
        }
        if (index > 0) {
            index--
            loadCurrent()
        } else {
            playback.seekTo(0)
        }
    }

    private fun playNext(fromCompletion: Boolean) {
        if (!fromCompletion) {
            queue.getOrNull(index)?.let { taste.add(it, "skip") }
        }
        if (index + 1 < queue.size) {
            index++
            loadCurrent()
            return
        }
        val current = queue.getOrNull(index) ?: return
        val prefs = getSharedPreferences("vistamusic", MODE_PRIVATE)
        if (!prefs.getBoolean("auto_dj", true)) return
        playbackScope.launch {
            val suggested = runCatching {
                val related = if (current.audio.startsWith("youtube:"))
                    runCatching {
                        NativeMusic.relatedTo(current.audio.removePrefix("youtube:"))
                    }.getOrDefault(emptyList())
                else emptyList()
                val chart = runCatching { NativeMusic.trending("US") }
                    .getOrDefault(emptyList())
                val discovered = taste.nextSongs(current, queue.map { it.id }.toSet(),
                    emptyList(), chart, catalog)
                (related + discovered).distinctBy { it.id }
                    .filterNot { next -> queue.any { it.id == next.id } }.take(15)
            }.getOrDefault(emptyList())
            if (queue.getOrNull(index)?.id != current.id || suggested.isEmpty()) return@launch
            queue = queue + suggested
            index++
            loadCurrent()
        }
    }

    override fun onUpdateNotification(
        session: MediaSession, startInForegroundRequired: Boolean
    ) {
        super.onUpdateNotification(session, startInForegroundRequired)
        android.util.Log.d("VistaMusicMedia",
            "System media notification updated; foreground=" + startInForegroundRequired +
                " items=" + playback.mediaItemCount +
                " state=" + playback.playbackState)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        serial++
        currentArtJob?.cancel()
        currentLoadJob?.cancel()
        playbackScope.cancel()
        if (::favoritePrefs.isInitialized)
            favoritePrefs.unregisterOnSharedPreferenceChangeListener(favoritesChangeListener)
        session?.release()
        if (::playback.isInitialized) playback.release()
        session = null
        super.onDestroy()
    }
}
