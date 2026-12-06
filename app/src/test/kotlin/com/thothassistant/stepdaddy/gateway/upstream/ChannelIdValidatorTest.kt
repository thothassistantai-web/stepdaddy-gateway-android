package com.thothassistant.stepdaddy.gateway.upstream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelIdValidatorTest {
    private val known = setOf("51", "857", "52", "44", "35")

    @Test
    fun rejectsMalformedIds() {
        listOf("00", "0", "", " ", "abc", "051", "51a", "1234567", "-1").forEach { id ->
            assertFalse("'$id' must be rejected", ChannelIdValidator.isAcceptable(id, known))
        }
    }

    @Test
    fun rejectsWellFormedIdsNotInCatalog() {
        assertFalse(ChannelIdValidator.isAcceptable("999999", known))
        assertFalse(ChannelIdValidator.isAcceptable("53", known))
    }

    @Test
    fun acceptsCatalogIds() {
        assertTrue(ChannelIdValidator.isAcceptable("51", known))
        assertTrue(ChannelIdValidator.isAcceptable(" 857 ", known))
    }

    @Test
    fun emptyCatalogFallsBackToWellFormedCheck() {
        assertTrue(ChannelIdValidator.isAcceptable("999999", emptySet()))
        assertFalse(ChannelIdValidator.isAcceptable("00", emptySet()))
    }

    @Test
    fun allowUnlistedSkipsCatalogButNotFormat() {
        assertTrue(ChannelIdValidator.isAcceptable("999999", known, allowUnlisted = true))
        assertFalse(ChannelIdValidator.isAcceptable("00", known, allowUnlisted = true))
    }

    @Test(expected = ChannelNotFoundException::class)
    fun requireAcceptableThrowsNotFound() {
        ChannelIdValidator.requireAcceptable("00", known)
    }

    @Test
    fun notFoundIsNeverAMirrorFailure() {
        val verdict = MirrorFailureVerdict.of(ChannelNotFoundException("00"), null)
        assertTrue(verdict == MirrorFailureVerdict.OTHER)
    }
}
