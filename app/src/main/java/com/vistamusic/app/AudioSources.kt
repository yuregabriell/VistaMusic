package com.vistamusic.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import java.text.Normalizer
import java.util.Locale

/** Independent provider stages. Search metadata is not evidence that a stream exists. */
internal enum class AudioProvider { SAVED, NEWPIPE, PIPED, AUDIUS, JAMENDO }
internal data class ResolvedAudio(val url: String, val provider: AudioProvider)

internal object AudioSources {
    fun order(song: Song, jamendoConfigured: Boolean): List<AudioProvider> = buildList {
        if (song.audio.startsWith("https://")) add(AudioProvider.SAVED)
        if (song.audio.startsWith("youtube:") || song.audio.startsWith("discover:")) {
            add(AudioProvider.NEWPIPE)
            add(AudioProvider.PIPED)
        }
        if (!song.id.startsWith("audius:")) add(AudioProvider.AUDIUS)
        if (jamendoConfigured && !song.id.startsWith("jamendo:")) add(AudioProvider.JAMENDO)
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT).replace(Regex("\\s+"), " ").trim()

    // Conservative matching: do not replace the song with a random cover,
    // a similar song, or a short preview. Names alone cannot prove recording identity.
    fun matches(requested: Song, candidate: Song): Boolean =
        requested.title.isNotBlank() && requested.artist.isNotBlank() &&
            normalize(requested.title) == normalize(candidate.title) &&
            normalize(requested.artist) == normalize(candidate.artist)

    private suspend fun youtubeId(song: Song): String {
        if (song.audio.startsWith("youtube:")) return song.audio.removePrefix("youtube:")
        return NativeMusic.search(song.title + " " + song.artist)
            .firstOrNull { matches(song, it) && it.audio.startsWith("youtube:") }
            ?.audio?.removePrefix("youtube:") ?: error("No matching track")
    }

    suspend fun resolve(song: Song, provider: AudioProvider, jamendoClientId: String): ResolvedAudio =
        withTimeout(25_000L) {
            val api = MusicApi()
            val query = song.title + " " + song.artist
            val url = when (provider) {
                AudioProvider.SAVED -> song.audio
                AudioProvider.NEWPIPE -> NativeMusic.resolveDirect(youtubeId(song))
                AudioProvider.PIPED -> LibreTubeAudio.resolve(youtubeId(song))
                AudioProvider.AUDIUS -> api.searchAudius(query).firstOrNull { matches(song, it) }?.audio
                AudioProvider.JAMENDO -> api.searchJamendo(query, jamendoClientId)
                    .firstOrNull { matches(song, it) }?.audio
            } ?: error("No matching stream")
            require(url.startsWith("https://")) { "Invalid audio URL" }
            ResolvedAudio(url, provider)
        }
}
