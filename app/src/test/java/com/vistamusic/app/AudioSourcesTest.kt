package com.vistamusic.app

import org.junit.Assert.*
import org.junit.Test

class AudioSourcesTest {
    private val track = Song("youtube:abc", "Superpowers", "Daniel Caesar", "", "youtube:abcdefghijk")
    @Test fun youtubeFallbackOrder() {
        assertEquals(listOf(AudioProvider.NEWPIPE, AudioProvider.PIPED, AudioProvider.AUDIUS, AudioProvider.JAMENDO), AudioSources.order(track, true))
        assertEquals(listOf(AudioProvider.NEWPIPE, AudioProvider.PIPED, AudioProvider.AUDIUS), AudioSources.order(track, false))
    }
    @Test fun directSourceFirst() {
        val direct = track.copy(id = "audius:abc", audio = "https://example.org/song")
        assertEquals(listOf(AudioProvider.SAVED, AudioProvider.JAMENDO), AudioSources.order(direct, true))
    }
    @Test fun rejectUnrelatedTracks() {
        assertTrue(AudioSources.matches(track, track.copy(title = " superpowers ", artist = "DANIEL CAESAR")))
        assertFalse(AudioSources.matches(track, track.copy(artist = "Other artist")))
        assertFalse(AudioSources.matches(track, track.copy(title = "Superpowers (live)")))
    }
}
