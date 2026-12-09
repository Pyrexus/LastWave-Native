package com.lastwave.app.playback

import android.content.Intent
import android.media.session.PlaybackState as PlatformPlaybackState
import android.os.SystemClock
import android.view.KeyEvent
import com.lastwave.app.data.playlist.LIKED_SONGS_MODE
import com.lastwave.app.data.playlist.SavedPlaylist
import com.lastwave.app.data.repository.ScrobbleRepository

import com.lastwave.app.widget.ActiveMediaSessionHolder
import com.lastwave.app.widget.wave.WavePlaylistShortcut
import com.lastwave.app.widget.wave.WaveWidgetActions
import com.lastwave.app.widget.wave.WaveWidgetUpdater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs



internal fun MusicPlaybackService.handleWaveWidgetMediaButton(intent: Intent) {
        @Suppress("DEPRECATION")
        val event = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return
        if (event.action != KeyEvent.ACTION_DOWN) return
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK,
            -> musicPlayer.togglePlayPause()
            KeyEvent.KEYCODE_MEDIA_NEXT -> musicPlayer.next()
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> musicPlayer.previous()
        }
    }

internal fun MusicPlaybackService.cleanTrackMetadata(title: String, artist: String): CleanTrackMetadata {
        if (title == cleanedSourceTitle && artist == cleanedSourceArtist) return cleanedMetadata
        val (cleanTitle, cleanArtist) = com.lastwave.app.util.cleanScrobbleMetadata(title, artist)
        cleanedSourceTitle = title
        cleanedSourceArtist = artist
        return CleanTrackMetadata(
            cleanTitle.ifBlank { title },
            cleanArtist.ifBlank { artist },
        ).also { cleanedMetadata = it }
    }

internal fun MusicPlaybackService.detectTransition(state: MusicPlayerState) {
        val track = state.current ?: return
        val isEpisode = track.mediaType != com.lastwave.app.playback.MediaType.SONG ||
            !track.showId.isNullOrBlank() ||
            track.artist.equals("Podcast", ignoreCase = true)
        val (cleanTitle, cleanArtist) = cleanTrackMetadata(track.title, track.artist)
        val key = if (isEpisode) "podcast:${track.videoId.orEmpty()}" else "${cleanArtist.lowercase()}|${cleanTitle.lowercase()}"
        if (key == detectedKey) {
            if (state.isPlaying && key != nowPlayingAnnouncedKey) {
                announceNowPlaying(state)
            }
            return
        }

        // If previous track reached threshold before transition but wasn't submitted yet, submit now
        val prev = pendingPreviousTrack
        if (prev != null && !submissionAttempted && accumulatedMs >= QUALIFIED_LISTEN_MS) {
            val (prevTitle, prevArtist) = cleanTrackMetadata(prev.title, prev.artist)
            val prevStartedAt = pendingPreviousStartedAt
            scope.launch(Dispatchers.IO) {
                runCatching {
                    scrobbleRepository.scrobble(
                        artist = prevArtist,
                        track = prevTitle,
                        album = prev.album,
                        timestampSec = prevStartedAt,
                        durationMs = prev.durationMs ?: 0L,
                    )
                }.onFailure { error ->
                    android.util.Log.e("MusicPlaybackService", "Deferred scrobble failed", error)
                }
            }
        }

        detectedKey = key
        pendingPreviousTrack = if (isEpisode) null else track
        pendingPreviousStartedAt = System.currentTimeMillis() / 1000
        nowPlayingAnnouncedKey = ""
        scrobbleRepository.resetNowPlaying()
        accumulatedMs = 0
        lastPositionMs = 0
        retryCount = 0
        startedAtEpochSec = System.currentTimeMillis() / 1000
        submissionAttempted = false

        if (state.isPlaying) {
            announceNowPlaying(state)
        }
    }

internal fun MusicPlaybackService.announceNowPlaying(state: MusicPlayerState) {
        val track = state.current ?: return
        if (track.mediaType != com.lastwave.app.playback.MediaType.SONG ||
            !track.showId.isNullOrBlank() ||
            track.artist.equals("Podcast", ignoreCase = true)
        ) return
        if (!state.isPlaying || !settings.submitNowPlaying) return
        // One announcement in flight at a time: during a rate-limit cooldown
        // each write can wait seconds on the shared write mutex — without this
        // guard the 1s detector loop would stack duplicate announcements that
        // all fire once the cooldown clears.
        if (nowPlayingInFlight) return
        val (cleanTitle, cleanArtist) = cleanTrackMetadata(track.title, track.artist)
        val key = "${cleanArtist.lowercase()}|${cleanTitle.lowercase()}"
        nowPlayingAnnouncedKey = key
        nowPlayingInFlight = true
        scope.launch(Dispatchers.IO) {
            try {
                val result = scrobbleRepository.updateNowPlaying(cleanArtist, cleanTitle, track.album)
                when {
                    result is ScrobbleRepository.Result.Success -> Unit
                    result is ScrobbleRepository.Result.Failed && result.retryable -> {
                        // Transient (rate limit / network): clear the announced key so
                        // the 1s detector loop re-attempts once the rate shield
                        // clears, instead of leaving Now Playing silently dead for
                        // the rest of the track.
                        if (nowPlayingAnnouncedKey == key) nowPlayingAnnouncedKey = ""
                    }
                    else -> Unit
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // A throw here used to escape via try/finally with no catch
                // and (before the scope handler existed) kill the process.

                android.util.Log.e("MusicPlaybackService", "updateNowPlaying failed", e)
            } finally {
                nowPlayingInFlight = false
            }
        }
    }

internal fun MusicPlaybackService.startDetector() {
        detectorJob?.cancel()
        detectorJob = scope.launch {
            var wasPlaying = false
            while (true) {
                delay(1_000)
                val state = musicPlayer.state.value
                val track = state.current

                // Nothing to count while paused or idle: wait for playback
                // instead of waking (and running the metadata regexes) every second.
                if (track == null || !state.isPlaying) {
                    wasPlaying = false
                    musicPlayer.state.first { it.isPlaying && it.current != null }
                    continue
                }

                if (track.mediaType != com.lastwave.app.playback.MediaType.SONG ||
                    !track.showId.isNullOrBlank() ||
                    track.artist.equals("Podcast", ignoreCase = true)
                ) {
                    // Podcast episodes are never scrobbled. The detector still
                    // has to keep its position bookkeeping in sync so the
                    // timer below does not count stale seconds. The scrobble
                    // latch stays untouched: the next song must be able to
                    // scrobble normally.
                    wasPlaying = true
                    lastPositionMs = state.positionMs
                    accumulatedMs = 0L
                    continue
                }

                val (cleanTitle, cleanArtist) = cleanTrackMetadata(track.title, track.artist)
                val key = "${cleanArtist.lowercase()}|${cleanTitle.lowercase()}"

                // Announce Now Playing when transitioning to playing or if not yet announced
                if (!wasPlaying || key != nowPlayingAnnouncedKey) {
                    announceNowPlaying(state)
                }
                wasPlaying = true

                // Check for track replay / restart
                if (state.positionMs in 1..4_000 && lastPositionMs > 20_000L && accumulatedMs > 15_000L) {
                    accumulatedMs = 0L
                    startedAtEpochSec = System.currentTimeMillis() / 1000
                    submissionAttempted = false
                    retryCount = 0
                    nowPlayingAnnouncedKey = ""
                    scrobbleRepository.resetNowPlaying()
                    announceNowPlaying(state)
                }
                accumulatedMs += listeningProgressIncrement(lastPositionMs, state.positionMs)
                lastPositionMs = state.positionMs

                if (submissionAttempted) continue

                if (accumulatedMs < QUALIFIED_LISTEN_MS) continue

                submissionAttempted = true
                val submittedStartedAt = startedAtEpochSec
                scope.launch(Dispatchers.IO) {
                    runCatching {
                        when (val result = scrobbleRepository.scrobble(
                            artist = cleanArtist,
                            track = cleanTitle,
                            album = track.album,
                            timestampSec = submittedStartedAt,
                            durationMs = state.durationMs.takeIf { it > 0L } ?: track.durationMs ?: 0L,
                        )) {
                            ScrobbleRepository.Result.Success -> {
                                val current = musicPlayer.state.value
                                if (settings.submitNowPlaying && current.isPlaying &&
                                    current.current == track && startedAtEpochSec == submittedStartedAt
                                ) {
                                    scrobbleRepository.updateNowPlaying(cleanArtist, cleanTitle, track.album)
                                }
                            }
                            ScrobbleRepository.Result.NoSessionKey -> Unit
                            is ScrobbleRepository.Result.Failed -> {
                                if (result.retryable && retryCount < 3 && startedAtEpochSec == submittedStartedAt) {
                                    retryCount++
                                    submissionAttempted = false
                                }
                            }
                        }
                    }.onFailure { error ->
                        android.util.Log.e("MusicPlaybackService", "Scrobble submission crashed", error)
                    }
                }
            }
        }
    }

internal fun MusicPlaybackService.publishSystemState(state: MusicPlayerState) {
        val track = state.current
        // Transport-control target is cheap and must stay fresh every emission.
        val active = ActiveMediaSessionHolder.controller
        val otherAppIsPlaying = active?.packageName != packageName &&
            active?.playbackState?.state == PlatformPlaybackState.STATE_PLAYING
        if (track != null && (state.isPlaying || active == null || !otherAppIsPlaying)) {
            ActiveMediaSessionHolder.controller = ownController
        }

        broadcastLegacyState(state)
        val inCar = isCarMode()
        if (inCar && carLyricsOn && track != null) loadCarLyrics(track, state.durationMs)
        sessionPlayer.publish()
        publishSessionButtons(state)
    }

internal suspend fun MusicPlaybackService.loadWavePlaylistShortcuts(): List<WavePlaylistShortcut> =
        withContext(Dispatchers.IO) {
            val playlists = try {
                playlistRepository.getAll()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.w("MusicPlaybackService", "Wave playlist shortcuts unavailable", error)
                emptyList()
            }
            playlists
                .asSequence()
                .filter { playlist ->
                    playlist.mode != LIKED_SONGS_MODE &&
                        playlist.title.isNotBlank() &&
                        (playlist.tracks.isNotEmpty() || (playlist.remoteTrackCount ?: 0) > 0)
                }
                .sortedWith(
                    compareByDescending<SavedPlaylist> { it.isPinned }
                        .thenByDescending { it.createdAtMillis },
                )
                .take(MAX_WAVE_USER_PLAYLISTS)
                .map { playlist ->
                    WavePlaylistShortcut(
                        id = WaveWidgetActions.PLAYLIST_USER_PREFIX + playlist.id,
                        title = playlist.title.trim(),
                    )
                }
                .toList()
        }

    /**
     * The service's main collector deliberately drops ordinary playing-position
     * ticks. Watch the unfiltered stream only for a real discontinuity so a
     * seek can reset the Wave widget's extrapolation anchor without restoring
     * the high-frequency widget work that collector avoids.
     */
internal fun MusicPlaybackService.detectWaveSeek(state: MusicPlayerState) {
        val nowMs = SystemClock.elapsedRealtime()
        val previous = lastWaveObservedState
        if (
            previous != null &&
            previous.current == state.current &&
            previous.current != null &&
            previous.isPlaying &&
            state.isPlaying
        ) {
            val elapsedMs = (nowMs - lastWaveObservedAtMs).coerceAtLeast(0L)
            val expectedAdvanceMs = (elapsedMs * previous.speed.coerceAtLeast(0f)).toLong()
            val actualAdvanceMs = state.positionMs - previous.positionMs
            if (abs(actualAdvanceMs - expectedAdvanceMs) >= WAVE_SEEK_DISCONTINUITY_MS) {
                publishWaveWidget(state, force = true)
            }
        }
        lastWaveObservedState = state
        lastWaveObservedAtMs = nowMs
    }

internal fun MusicPlaybackService.publishWaveWidget(state: MusicPlayerState, force: Boolean = false) {
        val track = state.current
        val isLiked = track?.let(trackLikeController::isLiked) == true
        val shortcuts = wavePlaylistShortcuts
        val resolvedArtworkUri = artworkUrl ?: track?.artworkUrl
        val bitmap = artworkBitmap
        val signature = buildString {
            append(track).append('|')
            append(state.queue.hashCode()).append('|')
            append(state.currentIndex).append('|')
            append(state.isPlaying).append('|')
            append(state.positionMs).append('|')
            append(state.durationMs).append('|')
            append(state.shuffleEnabled).append('|')
            append(state.repeatMode).append('|')
            append(isLiked).append('|')
            append(resolvedArtworkUri).append('|')
            append(bitmap?.let { System.identityHashCode(it) } ?: 0).append('|')
            append(shortcuts.hashCode())
        }
        if (!force && signature == waveWidgetSignature) return
        waveWidgetSignature = signature
        scope.launch {
            WaveWidgetUpdater.publish(
                context = this@publishWaveWidget,
                playerState = state,
                isLiked = isLiked,
                artworkUri = resolvedArtworkUri,
                bitmap = bitmap,
                playlists = shortcuts,
            )
        }
    }
