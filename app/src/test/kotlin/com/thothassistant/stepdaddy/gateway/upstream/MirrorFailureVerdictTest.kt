package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class MirrorFailureVerdictTest {
    @Test
    fun turnstileHandshakeIsTurnstile() {
        assertEquals(
            MirrorFailureVerdict.TURNSTILE,
            MirrorFailureVerdict.of(TurnstileHandshakeException("turnstile_ticket_provider_unconfigured"), null),
        )
        assertEquals(
            MirrorFailureVerdict.TURNSTILE,
            MirrorFailureVerdict.of(TurnstileHandshakeException("turnstile_busy"), null),
        )
    }

    @Test
    fun wrappedPlaylistToken403IsTurnstile() {
        val wrapped = IllegalStateException("resportz chain failed", IOException("playlist_token_http_403"))
        assertEquals(MirrorFailureVerdict.TURNSTILE, MirrorFailureVerdict.of(wrapped, null))
    }

    @Test
    fun timeoutDuringHandshakeIsTurnstileNotMirrorTimeout() {
        val signal = TurnstileAttemptSignal().apply { markStarted() }
        assertEquals(
            MirrorFailureVerdict.TURNSTILE,
            MirrorFailureVerdict.of(MirrorAttemptTimeoutException("https://dlhd.pk", 8_000L), signal),
        )
        assertEquals("turnstile_timeout", MirrorFailureVerdict.turnstileReason(IOException("x"), signal))
    }

    @Test
    fun plainMirrorTimeoutAndConnectFailuresStrikeMirror() {
        assertEquals(
            MirrorFailureVerdict.MIRROR_FAILURE,
            MirrorFailureVerdict.of(MirrorAttemptTimeoutException("https://dlhd.pk", 8_000L), TurnstileAttemptSignal()),
        )
        assertEquals(
            MirrorFailureVerdict.MIRROR_FAILURE,
            MirrorFailureVerdict.of(IOException("Failed to connect to dlhd.st/1.2.3.4:443"), null),
        )
    }
}
