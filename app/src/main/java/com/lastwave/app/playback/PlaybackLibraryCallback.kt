package com.lastwave.app.playback

import android.content.Intent
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Rating
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import com.lastwave.app.R
import com.lastwave.app.playback.auto.AndroidAutoBrowseLibrary
import com.lastwave.app.playback.auto.AndroidAutoBrowser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

@OptIn(UnstableApi::class)
internal class PlaybackLibraryCallback(private val service: MusicPlaybackService) : MediaLibrarySession.Callback {
    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        if (!service.isAllowedMediaClient(controller.packageName, controller.uid)) return MediaSession.ConnectionResult.reject()
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
        SESSION_ACTIONS.forEach { commands.add(SessionCommand(it, Bundle.EMPTY)) }
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailableSessionCommands(commands.build()).build()
    }

    override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?): ListenableFuture<LibraryResult<MediaItem>> {
        val car = AndroidAutoBrowser.isCarRoot(browser.packageName, params?.extras) || params?.isRecent == true || params?.isSuggested == true
        if (car) service.autoBrowser.activate()
        val root = if (car) {
            if (params?.isRecent == true || params?.isSuggested == true) AndroidAutoBrowseLibrary.RECENT_ID else AndroidAutoBrowseLibrary.ROOT_ID
        } else AndroidAutoMediaLibrary.ROOT_ID
        val hints = LibraryParams.Builder().setRecent(params?.isRecent == true).setExtras(Bundle().apply {
            putInt(CONTENT_STYLE_BROWSABLE_HINT, if (car) 2 else CONTENT_STYLE_LIST)
            putInt(CONTENT_STYLE_PLAYABLE_HINT, CONTENT_STYLE_LIST)
            putBoolean("android.media.browse.SEARCH_SUPPORTED", true)
        }).build()
        return Futures.immediateFuture(LibraryResult.ofItem(folder(root), hints))
    }

    override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> {
        val load: suspend () -> LibraryResult<ImmutableList<MediaItem>> = {
            val items = if (parentId.startsWith("auto:")) service.carLibrary.get().loadChildren(parentId, service.musicPlayer.state.value, page, pageSize)
                else service.loadSessionChildren(parentId, page, pageSize, params?.extras)
            LibraryResult.ofItemList(items.map { it.toSessionItem() }, params)
        }
        return if (parentId.startsWith("auto:")) service.autoBrowser.load(
            "${browser.packageName}|$parentId|$page|$pageSize", LibraryResult.ofItemList(emptyList(), params), load,
        ) else service.sessionFuture(load)
    }

    override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
        val queue = service.musicPlayer.state.value.queue
        val item = queue.withIndex().firstOrNull { OriginOsMusicCard.mediaIdOf(it.index, it.value) == mediaId }
        val found = item?.value?.toMediaItem()?.let { track -> track.buildUpon().setMediaId(mediaId)
            .setMediaMetadata(track.mediaMetadata.buildUpon().setIsBrowsable(false).setIsPlayable(true).build()).build() }
        return Futures.immediateFuture(LibraryResult.ofItem(found ?: folder(mediaId), null))
    }

    override fun onUnsubscribe(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String): ListenableFuture<LibraryResult<Void>> {
        service.autoBrowser.unsubscribe("${browser.packageName}|$parentId|")
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> = service.sessionFuture {
        val items = service.searchSessionLibrary(browser, query, params)
        session.notifySearchResultChanged(browser, query, items.size, params)
        LibraryResult.ofVoid()
    }

    override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = service.sessionFuture {
        val items = service.searchSessionLibrary(browser, query, params)
        val from = (page.toLong() * pageSize).coerceAtMost(items.size.toLong()).toInt()
        LibraryResult.ofItemList(items.drop(from).take(pageSize).map { it.toSessionItem() }, params)
    }

    override fun onAddMediaItems(session: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>): ListenableFuture<List<MediaItem>> = Futures.immediateFuture(mediaItems)

    override fun onPlaybackResumption(session: MediaSession, controller: MediaSession.ControllerInfo, isForPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
        service.musicPlayer.restoreSessionIfNeeded()
        val state = service.musicPlayer.state.value
        val current = state.current ?: return Futures.immediateFailedFuture(
            UnsupportedOperationException("No saved playback to resume"),
        )
        val items = current.let { track -> listOf(track.toMediaItem().buildUpon()
            .setMediaId(OriginOsMusicCard.mediaIdOf(state.currentIndex, track)).build()) }
        return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(items, 0, state.positionMs))
    }

    override fun onSetRating(session: MediaSession, controller: MediaSession.ControllerInfo, rating: Rating): ListenableFuture<SessionResult> {
        if (rating is HeartRating && rating.isRated) service.setCurrentTrackLiked(rating.isHeart)
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    override fun onSetRating(session: MediaSession, controller: MediaSession.ControllerInfo, mediaId: String, rating: Rating): ListenableFuture<SessionResult> = onSetRating(session, controller, rating)

    override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
        when (customCommand.customAction) {
            ACTION_LIKE -> service.toggleNotificationLike()
            ACTION_REPEAT, ACTION_TOGGLE_REPEAT -> service.musicPlayer.cycleRepeatMode()
            ACTION_SHUFFLE -> service.musicPlayer.toggleShuffle()
            ACTION_LYRICS -> {
                service.carLyricsOn = !service.carLyricsOn
                service.carPrefs.edit().putBoolean(KEY_CAR_LYRICS, service.carLyricsOn).apply()
                service.publishSystemState(service.musicPlayer.state.value)
            }
            OriginOsMusicCard.ACTION_PLAY_MODE -> service.setOriginOsLoopMode(args.getInt(OriginOsMusicCard.KEY_LOOP_MODE))
            else -> return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
        if (!intent.getBooleanExtra(com.lastwave.app.widget.wave.WaveWidgetActionReceiver.EXTRA_WAVE_WIDGET, false)) return false
        service.handleWaveWidgetMediaButton(intent)
        return true
    }
}

private val SESSION_ACTIONS = listOf(ACTION_LIKE, ACTION_REPEAT, ACTION_TOGGLE_REPEAT, ACTION_SHUFFLE, ACTION_LYRICS, OriginOsMusicCard.ACTION_PLAY_MODE)

@OptIn(UnstableApi::class)
internal fun MusicPlaybackService.publishSessionButtons(state: MusicPlayerState) {
    val liked = state.current?.let { trackLikeController.isLiked(it) } == true
    val actions = NotificationRepeatAction.buildCustomLayout(liked, state.repeatMode)
    val signature = "$liked|${state.repeatMode}|${state.shuffleEnabled}|${isCarMode()}|$carLyricsOn"
    if (signature == systemStateSignature) return
    systemStateSignature = signature
    val buttons = actions.mapIndexed { index, action ->
        CommandButton.Builder(CommandButton.ICON_UNDEFINED).setCustomIconResId(action.iconRes)
            .setDisplayName(action.name).setSessionCommand(SessionCommand(action.action, Bundle.EMPTY))
            .setSlots(if (index == 0) CommandButton.SLOT_BACK_SECONDARY else CommandButton.SLOT_FORWARD_SECONDARY).build()
    }.toMutableList()
    if (isCarMode()) buttons += CommandButton.Builder(CommandButton.ICON_UNDEFINED)
        .setCustomIconResId(if (carLyricsOn) R.drawable.ic_auto_lyrics else R.drawable.ic_auto_lyrics_off)
        .setDisplayName(if (carLyricsOn) "Lyrics on" else "Lyrics off")
        .setSessionCommand(SessionCommand(ACTION_LYRICS, Bundle.EMPTY)).build()
    mediaSession?.setMediaButtonPreferences(buttons)
}

internal fun <T> MusicPlaybackService.sessionFuture(block: suspend () -> T): ListenableFuture<T> {
    val future = SettableFuture.create<T>()
    val job = scope.launch {
        try {
            future.set(withTimeout(15_000L) { block() })
        } catch (cancelled: CancellationException) {
            future.cancel(false)
            throw cancelled
        } catch (error: Exception) {
            future.setException(error)
        }
    }
    future.addListener({ if (future.isCancelled) job.cancel() }, MoreExecutors.directExecutor())
    return future
}

private fun folder(id: String) = MediaItem.Builder().setMediaId(id)
    .setMediaMetadata(MediaMetadata.Builder().setTitle("LastWave").setIsBrowsable(true).setIsPlayable(false).build()).build()

private fun MediaBrowserCompat.MediaItem.toSessionItem(): MediaItem = MediaItem.Builder()
    .setMediaId(mediaId.orEmpty()).setMediaMetadata(MediaMetadata.Builder()
        .setTitle(description.title).setSubtitle(description.subtitle).setArtist(description.subtitle)
        .setDescription(description.description).setArtworkUri(description.iconUri).setExtras(description.extras)
        .setIsBrowsable(isBrowsable).setIsPlayable(isPlayable).build()).build()

private suspend fun MusicPlaybackService.loadSessionChildren(parentId: String, page: Int, pageSize: Int, options: Bundle?): List<MediaBrowserCompat.MediaItem> {
    val state = musicPlayer.state.value
    if (OriginOsMusicCard.isList(parentId)) {
        if ((options?.getInt(OriginOsMusicCard.KEY_PAGE, 0) ?: 0) != 0) return emptyList()
        return when (parentId) {
            OriginOsMusicCard.LIST_CURRENT -> OriginOsMusicCard.singlePage(state.queue.mapIndexed { index, track ->
                MediaBrowserCompat.MediaItem(MediaDescriptionCompat.Builder().setMediaId(OriginOsMusicCard.mediaIdOf(index, track))
                    .setTitle(track.title).setSubtitle(track.artist).build(), MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)
            }, "Nothing playing", "Play something in LastWave")
            OriginOsMusicCard.LIST_FAVORITE -> OriginOsMusicCard.singlePage(withContext(Dispatchers.IO) { androidAutoLibrary.loadChildren(AndroidAutoMediaLibrary.PLAYLISTS_ID, state) }, "No playlists", "Your playlists show here")
            else -> OriginOsMusicCard.singlePage(withContext(Dispatchers.IO) { androidAutoLibrary.loadChildren(AndroidAutoMediaLibrary.DOWNLOADS_ID, state) }, "No downloads", "Music downloaded in LastWave shows here")
        }
    }
    val children = withContext(Dispatchers.IO) { androidAutoLibrary.loadChildren(parentId, state) }
    val from = (page.toLong() * pageSize).coerceAtMost(children.size.toLong()).toInt()
    return children.drop(from).take(pageSize)
}

private suspend fun MusicPlaybackService.searchSessionLibrary(browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): List<MediaBrowserCompat.MediaItem> =
    withContext(Dispatchers.IO) {
        if (AndroidAutoBrowser.isCarRoot(browser.packageName, browser.connectionHints) || params?.isRecent == true) carLibrary.get().search(query, params?.extras)
        else androidAutoLibrary.search(query)
    }

internal suspend fun MusicPlaybackService.prepareSessionRequest(item: MediaItem, positionMs: Long) {
    val query = item.requestMetadata.searchQuery
    if (!promoteForPlayback()) throw IllegalStateException("Playback service could not enter the foreground")
    val played = if (query != null) {
        if (isAutoBrowsing) carLibrary.get().playSearch(query, item.requestMetadata.extras, musicPlayer, false)
        else if (query.isBlank()) androidAutoLibrary.playAnything(musicPlayer, false)
        else androidAutoLibrary.playSearch(query, musicPlayer, false)
    } else when {
        item.mediaId == OriginOsMusicCard.EMPTY_LIST_MEDIA_ID -> false
        item.mediaId.startsWith("auto:") -> carLibrary.get().playMediaId(item.mediaId, musicPlayer, false)
        item.mediaId.isNotEmpty() && item.localConfiguration == null ->
            androidAutoLibrary.playMediaId(OriginOsMusicCard.queueMediaIdOf(item.mediaId), musicPlayer, false)
        else -> {
            musicPlayer.prepareQueueForSession(listOf(item.toPlayableTrack()), 0, positionMs.takeUnless { it == C.TIME_UNSET } ?: 0L, "LastWave")
            true
        }
    }
    if (!played) {
        publishCarPlaybackError("No playable tracks found")
        throw IllegalArgumentException("No playable tracks found")
    }
    val selected = musicPlayer.state.value.current?.mediaIdKey()
    val ready = musicPlayer.state.first { it.current?.mediaIdKey() != selected || !it.isBuffering || it.error != null }
    if (ready.current?.mediaIdKey() != selected) throw CancellationException("Playback selection changed")
    ready.error?.let { throw IllegalStateException(it) }
}
