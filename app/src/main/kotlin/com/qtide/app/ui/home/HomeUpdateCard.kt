package com.qtide.app.ui.home

import com.qtide.app.update.UpdateState

enum class HomeUpdateKind { AVAILABLE, DOWNLOADING, DOWNLOADED, FAILED }

data class HomeUpdateCardModel(
    val kind: HomeUpdateKind,
    val version: String,
    val bytesRead: Long = 0L,
    val totalBytes: Long = 0L,
    val sizeBytes: Long = 0L,
)

/**
 * Pure visibility/state rules for the Home update card:
 *  - Available / Downloading / DownloadFailed / Downloaded show the sheet;
 *  - "Later" only hides the sheet for the current session/foreground check, never persisted:
 *    a fresh foreground check (app restart or return to the app) shows it again;
 *  - a completed download switches the sheet to "Install";
 *  - every other update state (idle, checking, up to date, check failed) shows nothing.
 */
object HomeUpdateCards {

    fun model(state: UpdateState): HomeUpdateCardModel? = when (state) {
        is UpdateState.Available -> HomeUpdateCardModel(
            HomeUpdateKind.AVAILABLE,
            state.info.version,
            sizeBytes = state.info.apk?.size ?: 0L,
        )
        is UpdateState.Downloading -> HomeUpdateCardModel(
            HomeUpdateKind.DOWNLOADING,
            state.info.version,
            state.bytesRead,
            state.totalBytes,
            sizeBytes = state.info.apk?.size ?: 0L,
        )
        is UpdateState.Downloaded -> HomeUpdateCardModel(
            HomeUpdateKind.DOWNLOADED,
            state.info.version,
            sizeBytes = state.info.apk?.size ?: 0L,
        )
        is UpdateState.DownloadFailed -> HomeUpdateCardModel(
            HomeUpdateKind.FAILED,
            state.info.version,
            sizeBytes = state.info.apk?.size ?: 0L,
        )
        else -> null
    }
}
