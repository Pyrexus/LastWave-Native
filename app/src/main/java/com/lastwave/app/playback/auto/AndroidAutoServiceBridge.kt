package com.lastwave.app.playback.auto

import android.os.Bundle
import com.lastwave.app.playback.MusicPlaybackService
import com.lastwave.app.playback.MusicPlayerState
import com.lastwave.app.playback.demoteIfIdle
import com.lastwave.app.playback.publishCarPlaybackError
import com.lastwave.app.playback.publishSessionButtons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal fun MusicPlaybackService.playAndroidAutoMediaId(mediaId: String) = launchAndroidAutoPlayback {
    carLibrary.get().playMediaId(mediaId, musicPlayer)
}

internal fun MusicPlaybackService.playAndroidAutoSearch(query: String, extras: Bundle?) = launchAndroidAutoPlayback {
    carLibrary.get().playSearch(query, extras, musicPlayer)
}

private fun MusicPlaybackService.launchAndroidAutoPlayback(play: suspend () -> Boolean) {
    autoBrowser.activate()
    autoPlaybackJob?.cancel()
    // A controller command can arrive while the app has no activity or started service.
    if (!promoteForPlayback()) return
    autoPlaybackJob = scope.launch {
        try {
            val played = withTimeoutOrNull(15_000L) { play() } ?: false
            if (!played) publishAndroidAutoError(AndroidAutoPlayback.failure(null, "No playable tracks found. Open LastWave on your phone"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            publishAndroidAutoError(AndroidAutoPlayback.failure(error))
        } finally {
            demoteIfIdle()
        }
    }
}

private fun MusicPlaybackService.publishAndroidAutoError(error: AndroidAutoPlayback.Error) {
    publishCarPlaybackError(error.message)
}

internal fun MusicPlaybackService.publishAndroidAutoSystemState(state: MusicPlayerState) {
    sessionPlayer.publish()
    publishSessionButtons(state)
}
