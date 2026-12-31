package com.qtide.app.update

/**
 * Pure rules for the automatic update check that runs whenever the app comes to the
 * foreground (cold start or return from the background).
 */
object UpdateCheckPolicy {
    /**
     * Automatic foreground checks run every time when enabled, unless a check is already in
     * flight or a download / ready-to-install APK owns the state. The old 24-hour guard is
     * intentionally gone: a new release published while the app was closed or in the
     * background is picked up on the next launch/resume.
     */
    fun shouldCheck(autoCheck: Boolean, state: UpdateState): Boolean {
        if (!autoCheck) return false
        return when (state) {
            is UpdateState.Checking,
            is UpdateState.Downloading,
            is UpdateState.Downloaded -> false
            else -> true
        }
    }

    /**
     * A silent foreground check keeps a known Available / DownloadFailed state when the
     * network check fails, so a transient error never closes an already-open update sheet.
     */
    fun keepsKnownUpdateOnFailure(showChecking: Boolean, state: UpdateState): Boolean =
        !showChecking && (state is UpdateState.Available || state is UpdateState.DownloadFailed)
}
