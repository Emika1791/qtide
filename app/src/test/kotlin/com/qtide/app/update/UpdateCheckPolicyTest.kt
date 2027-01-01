package com.qtide.app.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Foreground update-check policy: every launch/resume while enabled, never during download. */
class UpdateCheckPolicyTest {

    private fun info(version: String) = UpdateInfo(
        version = version,
        tagName = "v$version",
        notes = "",
        htmlUrl = "https://github.com/ggottes/qtide/releases/tag/v$version",
        apk = ReleaseAsset(name = "qtide_universal.apk", url = "https://example.invalid/a.apk", size = 1L, sha256 = null),
    )

    @Test
    fun checksWhenAutoCheckIsEnabledAndNoWorkIsInFlight() {
        assertTrue(UpdateCheckPolicy.shouldCheck(true, UpdateState.Idle))
        assertTrue(UpdateCheckPolicy.shouldCheck(true, UpdateState.UpToDate("1.7.0", 1L)))
        assertTrue(UpdateCheckPolicy.shouldCheck(true, UpdateState.CheckFailed(1L)))
        assertTrue(UpdateCheckPolicy.shouldCheck(true, UpdateState.Available(info("1.7.4"), 1L)))
        assertTrue(UpdateCheckPolicy.shouldCheck(true, UpdateState.DownloadFailed(info("1.7.4"))))
    }

    @Test
    fun respectsDisabledAutoCheckAndSkipsActiveDownloads() {
        assertFalse(UpdateCheckPolicy.shouldCheck(false, UpdateState.Idle))
        assertFalse(UpdateCheckPolicy.shouldCheck(true, UpdateState.Checking))
        assertFalse(UpdateCheckPolicy.shouldCheck(true, UpdateState.Downloading(info("1.7.4"), 1L, 2L)))
        assertFalse(UpdateCheckPolicy.shouldCheck(true, UpdateState.Downloaded(info("1.7.4"), "/tmp/a.apk")))
    }

    @Test
    fun silentFailureKeepsAKnownUpdateButManualCheckPublishesFailure() {
        val available = UpdateState.Available(info("1.7.4"), 1L)
        val failed = UpdateState.DownloadFailed(info("1.7.4"))
        assertFalse(UpdateCheckPolicy.keepsKnownUpdateOnFailure(showChecking = false, state = UpdateState.Idle))
        assertFalse(UpdateCheckPolicy.keepsKnownUpdateOnFailure(showChecking = true, state = available))
        assertTrue(UpdateCheckPolicy.keepsKnownUpdateOnFailure(showChecking = false, state = available))
        assertTrue(UpdateCheckPolicy.keepsKnownUpdateOnFailure(showChecking = false, state = failed))
    }
}
