package com.lastwave.app.playback

import android.net.Uri
import android.os.Looper
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.lastwave.app.playback.auto.AndroidAutoArtworkProvider

/** A stable controller target while ExoPlayer decks and local/Cast output change. */
@OptIn(UnstableApi::class)
internal class PlaybackSessionPlayer(private val service: MusicPlaybackService) : SimpleBasePlayer(Looper.getMainLooper()) {
    private val engine get() = service.musicPlayer
    private var artworkSource: android.graphics.Bitmap? = null
    private var artworkBytes: ByteArray? = null

    private var preparation: ListenableFuture<Unit>? = null
    private var playAfterPreparation = false

    fun publish() = invalidateState()

    override fun getState(): State {
        val state = engine.state.value
        val queue = state.queue.ifEmpty { state.current?.let(::listOf).orEmpty() }
        val index = if (queue.isEmpty()) C.INDEX_UNSET else state.currentIndex.coerceIn(queue.indices)
        val suppressed = !state.isCasting && engine.isPlaybackFocusSuppressed
        val error = state.error?.let { PlaybackException(it, null, PlaybackException.ERROR_CODE_UNSPECIFIED) }
        val playlist = queue.mapIndexed { itemIndex, track ->
            val current = itemIndex == index
            val duration = if (current) state.durationMs else track.durationMs ?: 0L
            MediaItemData.Builder("${itemIndex}:${track.mediaIdKey()}")
                .setMediaItem(sessionItem(track, itemIndex, current, state))
                .setDurationUs(if (duration > 0) duration * 1_000 else C.TIME_UNSET)
                .setIsSeekable(true)
                .build()
        }
        val commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP,
            Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_SET_SHUFFLE_MODE,
            Player.COMMAND_SET_SPEED_AND_PITCH, Player.COMMAND_GET_VOLUME, Player.COMMAND_SET_VOLUME,
            Player.COMMAND_GET_AUDIO_ATTRIBUTES, Player.COMMAND_GET_DEVICE_VOLUME,
        ).apply {
            if (state.isCasting) addAll(Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS, Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS)
        }.build()
        return State.Builder()
            .setAvailableCommands(commands)
            .setPlaylist(playlist)
            .setPlaylistMetadata(MediaMetadata.Builder().setTitle(state.sourceLabel).build())
            .setCurrentMediaItemIndex(index)
            .setPlaybackState(when {
                playlist.isEmpty() || error != null -> Player.STATE_IDLE
                state.isBuffering -> Player.STATE_BUFFERING
                else -> Player.STATE_READY
            })
            .setPlayerError(error)
            .setPlayWhenReady(state.isPlaying || suppressed || (state.isBuffering && preparation?.isDone != false), Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackSuppressionReason(if (suppressed) Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS else Player.PLAYBACK_SUPPRESSION_REASON_NONE)
            .setIsLoading(state.isBuffering && error == null && playlist.isNotEmpty())
            .setContentPositionMs(state.positionMs.coerceAtLeast(0))
            .setContentBufferedPositionMs(PositionSupplier.getConstant(state.bufferedPositionMs.coerceAtLeast(0)))
            .setPlaybackParameters(PlaybackParameters(state.speed, state.pitch))
            .setRepeatMode(state.repeatMode)
            .setShuffleModeEnabled(state.shuffleEnabled)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build())
            .setVolume(state.appVolume.coerceIn(0f, 1f))
            .setDeviceInfo(if (state.isCasting) DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).setMaxVolume(100).build() else DeviceInfo.UNKNOWN)
            .setDeviceVolume(if (state.isCasting) (state.appVolume * 100).toInt().coerceIn(0, 100) else 0)
            .build()
    }

    private fun sessionItem(track: PlayableTrack, index: Int, current: Boolean, state: MusicPlayerState): MediaItem {
        val liked = service.trackLikeController.isLiked(track)
        val inCar = current && service.isCarMode()
        val subtitle = if (inCar) carSubtitle(track.artist, qualityBadgeLabel(state),
            if (service.carLyricsOn) lyricLineAt(service.carLyricsLines, state.positionMs) else null) else track.artist
        val art = if (current) service.artworkUrl ?: track.artworkUrl else track.artworkUrl
        val metadata = MediaMetadata.Builder()
            .setTitle(track.title).setArtist(track.artist).setAlbumTitle(track.album)
            .setDisplayTitle(track.title).setSubtitle(subtitle)
            .setArtworkUri(if (service.isAutoBrowsing) AndroidAutoArtworkProvider.uriFor(service, art) else art?.let(Uri::parse))
            .setUserRating(HeartRating(liked)).setOverallRating(HeartRating(liked))
            .setIsBrowsable(false).setIsPlayable(true)
            .setMediaType(if (track.mediaType == MediaType.PODCAST_EPISODE) MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE else MediaMetadata.MEDIA_TYPE_MUSIC)
            .setExtras(Bundle().apply {
                putLong(OriginOsMusicCard.KEY_SUPPORT_EVENT, OriginOsMusicCard.SUPPORTED_EVENTS)
                putLong(OriginOsMusicCard.KEY_LOOP_MODE, OriginOsMusicCard.loopModeOf(state.shuffleEnabled, state.repeatMode).toLong())
            })
        if (current) {
            val bitmap = service.artworkBitmap?.takeIf { !it.isRecycled }
            if (bitmap !== artworkSource) {
                artworkSource = bitmap
                artworkBytes = bitmap?.let { source ->
                    val limit = service.sessionArtworkLimitPx
                    val scale = minOf(1f, limit.toFloat() / maxOf(source.width, source.height))
                    val scaled = if (scale < 1) android.graphics.Bitmap.createScaledBitmap(source,
                        (source.width * scale).toInt().coerceAtLeast(1), (source.height * scale).toInt().coerceAtLeast(1), true) else source
                    java.io.ByteArrayOutputStream().use { bytes ->
                        scaled.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bytes)
                        if (scaled !== source) scaled.recycle()
                        bytes.toByteArray()
                    }
                }
            }
            artworkBytes?.let { metadata.setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) }
        }
        return MediaItem.Builder().setMediaId(OriginOsMusicCard.mediaIdOf(index, track)).setMediaMetadata(metadata.build()).build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        val pending = preparation
        if (pending != null && !pending.isDone) {
            playAfterPreparation = playWhenReady
            return pending
        }
        if (playWhenReady) engine.resume() else engine.pause()
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        engine.restoreSessionIfNeeded()
        return Futures.immediateVoidFuture()
    }

    // External Stop retains the restorable queue, like Pause from a headset.
    override fun handleStop(): ListenableFuture<*> = handleSetPlayWhenReady(false)
    override fun handleRelease(): ListenableFuture<*> {
        preparation?.cancel(false)
        return Futures.immediateVoidFuture()
    }
    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> { engine.setRepeatMode(repeatMode); return Futures.immediateVoidFuture() }
    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> { engine.setShuffleEnabled(shuffleModeEnabled); return Futures.immediateVoidFuture() }
    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        engine.setPlaybackParameters(playbackParameters.speed, playbackParameters.pitch)
        return Futures.immediateVoidFuture()
    }
    override fun handleSetVolume(volume: Float): ListenableFuture<*> { engine.setAppVolume(volume); return Futures.immediateVoidFuture() }
    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> = handleSetVolume(deviceVolume / 100f)
    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> = handleSetVolume((engine.state.value.appVolume + .05f).coerceAtMost(1f))
    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> = handleSetVolume((engine.state.value.appVolume - .05f).coerceAtLeast(0f))
    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> engine.next()
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> engine.previous()
            else -> if (mediaItemIndex != C.INDEX_UNSET && mediaItemIndex != engine.state.value.currentIndex) engine.seekToQueueItem(mediaItemIndex)
                else engine.seekTo(positionMs.takeUnless { it == C.TIME_UNSET } ?: 0)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        val requested = mediaItems.getOrNull(startIndex.takeIf { it >= 0 } ?: 0) ?: return Futures.immediateVoidFuture()
        val state = engine.state.value
        if (requested.mediaId == state.current?.let { OriginOsMusicCard.mediaIdOf(state.currentIndex, it) }) {
            if (startPositionMs != C.TIME_UNSET) engine.seekTo(startPositionMs)
            return Futures.immediateVoidFuture()
        }
        preparation?.cancel(false)
        playAfterPreparation = false
        val future = service.sessionFuture {
            service.prepareSessionRequest(requested, startPositionMs)
            if (playAfterPreparation) engine.resume()
        }
        preparation = future
        return future
    }
}

internal fun MusicPlayer.playFromLibrary(
    tracks: List<PlayableTrack>, index: Int = 0, positionMs: Long = 0,
    sourceLabel: String, playWhenReady: Boolean = true,
) {
    if (!playWhenReady) prepareQueueForSession(tracks, index, positionMs, sourceLabel)
    else if (tracks.getOrNull(index)?.mediaType == MediaType.PODCAST_EPISODE) playPodcastQueue(tracks, index, positionMs, sourceLabel)
    else playQueue(tracks, index, sourceLabel = sourceLabel)
}
