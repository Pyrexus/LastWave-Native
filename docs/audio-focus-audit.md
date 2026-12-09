# Audio focus and playback architecture audit

Audited against `origin/main` at `b2768993` on 2026-12-10. Paths and line numbers
in the inventory refer to that baseline, including code removed by this change.
The audit covers phone/TV playback, services, custom Android/native sinks, USB,
AutoMix, Cast, widgets and wearable transport controls. No build, unit tests,
instrumentation tests or device playback were run, as requested.

## Interruption workarounds found

| File | Functions / state | Evidence and disposition |
| --- | --- | --- |
| `playback/MusicPlayer.kt` | `audioFocusRequest`, `audioFocusChangeListener`, `requestMediaAudioFocus`, `abandonMediaAudioFocus`, `handleAudioFocusChange`, `pauseForAudioFocus`, `restoreAfterAudioFocus`, `setDucked`, `pauseInternal`, `listener.onPlayWhenReadyChanged` | One manual focus request covered all playback while ExoPlayer focus was disabled. Denied requests only logged and playback continued. The API 26 request had no legacy guard. Ducking changed only the active deck, could be overwritten by fades, and restored a stale slider level. Removed for normal playback; custom routes now use one API-compatible request in `CustomOutputAudioFocus`. |
| `playback/MusicPlayer.kt` | `createPlayer`, initial player restoration, AutoMix `onPerformDeckSwap`, `overlapSwapToStandby` | ExoPlayer was always configured with automatic focus disabled, including after deck swaps. Normal active decks now use media/music attributes and automatic focus. Standby decks own neither focus nor noisy handling. |
| `playback/AudioFocusPolicy.kt` | `actionFor`, `DUCK_VOLUME` | Duplicated Media3 focus decisions and a hardcoded 25% level. Its comment described a nonexistent public loss-exclusive callback. Removed, together with tests of that obsolete policy. |
| `playback/ZeroVolumePlaybackObserver.kt` | `register`, volume receiver `onReceive`, content observer `onChange`, `onVolumeChanged`, `shouldBlockPlayAction`, `onManualAction` | Watched all system settings and an undocumented volume broadcast, paused/resumed on zero-volume transitions, blocked explicit Play, and raised system volume to a hardcoded 10% floor. Removed with its preference, settings/search/TV entries, snackbar plumbing, stale baseline-profile entries and tests of the deleted behavior. |
| `playback/MusicPlayer.kt` | `refresh`, `updateRenderStallWatchdog`, `recoverSilentAdvance`, `handleNaturalTrackEnd`, ticker tail watchdogs, `togglePlayPause` | USB gating checked only `playWhenReady`; watchdogs could treat legitimate focus suppression as a silent/stuck track, and a displayed Play button could act as Pause. These paths now observe suppression explicitly. |
| `playback/MusicPlayerAutomix.kt` | `handOffCrossfade`, `updateCrossfade`, `cancelCrossfade`, `armCrossfadeStandby` | Handoffs explicitly kept focus disabled. Fade writes overwrote manual ducking; plain crossfades also ignored the app-volume setting. Active focus/noisy ownership follows handoffs, musical gain is separated from focus gain, and plain fades retain app volume. |
| `playback/automix/engine/DualDeckTransportCoordinator.kt` | `setTransportPaused`, `start`, `run`, `finish`, `endTransition`, `resetDeck` | The transport helper paused both decks, which would abandon Media3's transient-loss recovery. It now parks the follower only. Gain writes use the shared helper; paused time does not expire the transition watchdog. |
| `playback/MusicPlaybackService.kt` | `onCreate`, compat session callbacks, service lifecycle | A manually populated `MediaSessionCompat` ran under `MediaBrowserServiceCompat`. Replaced by `MediaLibraryService` and one Media3 library session. |
| `playback/MusicPlaybackServiceSession.kt` | `publishSystemState`, former `publishSessionQueue` and `updateMediaSessionVolumeRouting` | Duplicated player state into a separately maintained compat session. Removed those writes; the stable session player projects the central engine state and forwards controller commands to it. |
| `playback/MusicPlaybackServiceCar.kt`, `playback/auto/AndroidAutoServiceBridge.kt` | `publishCarPlaybackError`, `publishAndroidAutoSystemState` | Separate compat state/error publication was replaced by Media3 session error/state APIs. Legacy browse objects remain conversion inputs, preserving existing library IDs. |

## Volume and pause code retained intentionally

| File | Functions | Reason |
| --- | --- | --- |
| `playback/MusicPlayerUsb.kt` | `manageDacSystemVolume` | One-time repair of a saved system volume from older auto-max builds; only restores when the current value is still maximum. It does not interrupt playback or force a new listening level. |
| `playback/ExclusiveUsbOutput.kt` | volume receiver, `ensureVolumeObserverLocked`, `syncListeningGain`, `listeningGainForDac`, `setVolume`, `setPaused`, `applyVolumeLocked` | Bridges physical volume keys to USB output, including remembered DAC listening gain and attach-time maximum-volume protection. It never infers a notification/call from volume. Fixed bit-perfect output now also obeys temporary focus attenuation. |
| `playback/NativeProcessingAudioSink.kt` | `setVolume`, `syncDelegateVolume`, `pause`, `play`, `tryConfigureInternalDirect`, `tryConfigureExclusiveUsb` | Required sink lifecycle, native-route selection and gain delivery. Renderer-thread markers distinguish app/fade gain from Media3 attenuation; inherited focus attenuation reaches both decks and exclusive output. A renderer restart no longer independently clears the USB transport pause. |
| `playback/DirectTrackStream.kt`, `InternalDirectOutput.kt`, `InternalDirectStream.kt`, `QualcommDirectTrack.kt` | `pause`, `flush`, `release`, `reuseLocked`, `prepareForNextItem` | Device/sink lifecycle, not interruption detection. |
| `playback/CapturingAudioSink.kt` | `setVolume`, `pause` | Delegation to the real sink; not a focus owner. |
| `playback/MusicPlayer.kt` | `setAppVolume`, sleep timer, `scheduleUnavailableMediaSkip`, quality-upgrade fade paths | Explicit user volume, timer expiry, error exhaustion and musical/source transitions. They remain; every gain write now uses the shared volume helper. |
| `playback/MusicPlayer.kt` | `updateRenderStallWatchdog` / `AudioManager.isMusicActive` | Existing stalled-output recovery, not notification polling. Retained with focus suppression excluded. It does not force-pause when other media becomes active. |
| `playback/cast/CastPlayback.kt`, `MusicPlayerCast.kt` | Cast `pause`, `setVolume`, `prepareForCast` | Remote receiver transport/volume. Local focus is released when moving to Cast. |
| `widget/WidgetActions.kt`, `widget/wave/WaveWidgetActions.kt` | `onAction`, `onReceive` | Explicit widget taps call central/system transport controls. No independent focus decisions. |
| `sync/PhoneWearableBridge.kt`, `wear/.../WatchPlaybackController.kt` | wearable command dispatch, `adjustVolume`, `setVolume` | Explicit user volume-key/slider commands. No volume/focus polling. |
| `playback/UsbDacMonitor.kt`, `InternalDirectOutput.kt` | USB receiver, `AudioDeviceCallback`, route refresh | Hardware/permission routing only. Physical exclusive USB disconnect now pauses the central player before fallback routing; ordinary wired/Bluetooth noisy events remain ExoPlayer-owned. |
| `app/src/main/cpp/AudioEngine.cpp`, `DirectOutputStream.cpp`, `DirectOutputBridge.cpp`, `QualcommDirectBridge.cpp` | native stream setup and `pause` / JNI pause entry points | Existing native sinks already use media/music attributes. Focus belongs to the Android host, not a second native policy. DSP/AutoEQ/format-conversion algorithms were not changed. |

No notification-listener, telephony receiver, VoIP-app list, media-app blacklist or
receiver that force-pauses on arbitrary notification/media broadcasts was found
in the audited playback layer.

The standalone Wear service was also checked: `WearPlaybackService.onCreate`
already uses `MediaSessionService`, media/music attributes with automatic focus,
and noisy handling, so it needs no architecture change.

## Resulting ownership and behavior

- Standard InnerTube, local and processed AudioTrack playback use ExoPlayer's
  built-in focus handling with `USAGE_MEDIA` / `AUDIO_CONTENT_TYPE_MUSIC`.
- USB-exclusive and internal-direct selected routes disable the competing
  ExoPlayer request and use one `AUDIOFOCUS_GAIN` request compatible with API 24+.
  Route-mode changes serialize the old owner's release before the new request.
- Custom output requests duck callbacks because the platform cannot attenuate
  usbdevfs/MMAP itself. May-duck keeps playback running and ramps PCM gain to
  20% over 150 ms; gain ramps it back. This multiplier never changes the user's
  app or system volume. Ordinary AudioTrack ducking/restoration is platform/Media3-owned.
- Transient loss suppresses ordinary playback or pauses custom output while
  retaining recovery intent. Only focus gain restores that intent. Explicit
  pause/stop, noisy disconnect, Cast and service teardown cancel recovery.
  Permanent loss pauses and abandons focus.
- AutoMix/crossfade/hot-swap decks share transport suppression and focus gain;
  fades retain their musical gain. Standby decks cannot acquire focus or
  independently consume noisy events.
- The Media3 service exposes a stable `SimpleBasePlayer` adapter because physical
  ExoPlayer decks can swap and output can move to Cast. It has no second queue,
  playback loop or focus policy: UI, session, notifications and widgets read the
  same `MusicPlayer.state` projection of the active output. Controller preparation
  and Play/Pause sequencing preserve the selected queue and saved resume position.

## Verification and limitations

Checked changed call sites, resource/preference references, the entire diff,
manifest service/receiver registration, exact Media3 1.9.0 Java API signatures,
and Kotlin syntax using tree-sitter. The parser has an existing error in the
unchanged body of `PlayerViewModel`; new/changed playback files parse without
errors. `git diff --check` is required before commit. These are static checks,
not proof of compilation or zero playback regressions.

Builds/tests were skipped by request. Device behavior still needs verification
for notification/navigation ducking, cellular/VoIP focus loss and gain, permanent
media takeover, explicit pause during interruptions, wired/Bluetooth/USB detach,
USB fixed/hardware/software volume, internal-direct fallback, AutoMix pause at
handoff, Cast volume routing, Android Auto browse/resumption and widget controls.

API behavior was checked against the published [Media3 1.9.0 common sources](https://dl.google.com/dl/android/maven2/androidx/media3/media3-common/1.9.0/media3-common-1.9.0-sources.jar),
[ExoPlayer sources](https://dl.google.com/dl/android/maven2/androidx/media3/media3-exoplayer/1.9.0/media3-exoplayer-1.9.0-sources.jar)
and [session sources](https://dl.google.com/dl/android/maven2/androidx/media3/media3-session/1.9.0/media3-session-1.9.0-sources.jar).

## Baseline call-site inventory

This exhaustive lexical inventory records the audited Kotlin pause, volume,
focus-request, noisy-event and volume-broadcast sites. It includes delegation,
explicit user commands and legitimate fades, not just workarounds. File paths,
source snippets and enclosing declarations identify each location in the baseline.

### app/src/main/java/com/lastwave/app/playback/CapturingAudioSink.kt

- `app/src/main/java/com/lastwave/app/playback/CapturingAudioSink.kt:141` ? `class CapturingAudioSink(`: `override fun setVolume(volume: Float) {`
- `app/src/main/java/com/lastwave/app/playback/CapturingAudioSink.kt:145` ? `class CapturingAudioSink(`: `override fun pause() {`

### app/src/main/java/com/lastwave/app/playback/DirectTrackStream.kt

- `app/src/main/java/com/lastwave/app/playback/DirectTrackStream.kt:216` ? `@RequiresApi(Build.VERSION_CODES.S)`: `fun pause() {`
- `app/src/main/java/com/lastwave/app/playback/DirectTrackStream.kt:217` ? `fun pause() {`: `runCatching { track?.pause() }`
- `app/src/main/java/com/lastwave/app/playback/DirectTrackStream.kt:224` ? `fun flush() {`: `runCatching { target.pause() }`
- `app/src/main/java/com/lastwave/app/playback/DirectTrackStream.kt:256` ? `fun release() {`: `runCatching { target.pause() }`

### app/src/main/java/com/lastwave/app/playback/ExclusiveUsbOutput.kt

- `app/src/main/java/com/lastwave/app/playback/ExclusiveUsbOutput.kt:137` ? `override fun onReceive(context: Context?, intent: Intent?) {`: `if (intent?.action != VOLUME_CHANGED_ACTION) return`
- `app/src/main/java/com/lastwave/app/playback/ExclusiveUsbOutput.kt:275` ? `@Singleton`: `fun setPaused(value: Boolean) {`
- `app/src/main/java/com/lastwave/app/playback/ExclusiveUsbOutput.kt:543` ? `@Singleton`: `fun setVolume(volume: Float) {`
- `app/src/main/java/com/lastwave/app/playback/ExclusiveUsbOutput.kt:1022` ? `private fun ensureVolumeObserverLocked() {`: `IntentFilter(VOLUME_CHANGED_ACTION),`
- `app/src/main/java/com/lastwave/app/playback/ExclusiveUsbOutput.kt:1303` ? `@Singleton`: `const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"`

### app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt

- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:415` ? `private fun reuseLocked(format: Format, srcEnc: Int): Boolean {`: `it.pause()`
- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:419` ? `private fun reuseLocked(format: Format, srcEnc: Int): Boolean {`: `it.pause()`
- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:423` ? `private fun reuseLocked(format: Format, srcEnc: Int): Boolean {`: `it.pause()`
- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:692` ? `@Singleton`: `fun pause() {`
- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:694` ? `fun pause() {`: `qualcommTrack?.pause()`
- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:695` ? `fun pause() {`: `track?.pause()`
- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:696` ? `fun pause() {`: `stream?.pause()`
- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:741` ? `fun prepareForNextItem() {`: `it.pause()`
- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:745` ? `fun prepareForNextItem() {`: `it.pause()`
- `app/src/main/java/com/lastwave/app/playback/InternalDirectOutput.kt:749` ? `fun prepareForNextItem() {`: `it.pause()`

### app/src/main/java/com/lastwave/app/playback/InternalDirectStream.kt

- `app/src/main/java/com/lastwave/app/playback/InternalDirectStream.kt:70` ? `class InternalDirectStream : AutoCloseable {`: `fun pause(): Boolean = handle != 0L && runCatching { nativePause(handle) }.getOrDefault(false)`

### app/src/main/java/com/lastwave/app/playback/MusicPlaybackService.kt

- `app/src/main/java/com/lastwave/app/playback/MusicPlaybackService.kt:274` ? `val session = MediaSessionCompat(this, "LastWavePlayer").apply {`: `override fun onPause() = musicPlayer.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlaybackService.kt:293` ? `val session = MediaSessionCompat(this, "LastWavePlayer").apply {`: `override fun onStop() = musicPlayer.pause()`

### app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt

- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:676` ? `@OptIn(UnstableApi::class)`: `/** Guard so pause() inside pauseForAudioFocus doesn't drop the restore flag. */`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:2137` ? `internal val playerDelegate = ResettableLazy {`: `restoredPlayer.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:2146` ? `internal val playerDelegate = ResettableLazy {`: `restoredPlayer.volume = appVolume`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:2147` ? `internal val playerDelegate = ResettableLazy {`: `runCatching { nativeAudioEngine.get().setOutputVolume(if (bitPerfectEnabled) 1f else appVolume) }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:2200` ? `init {`: `if (outgoing.playWhenReady) incoming.play() else incoming.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:2261` ? `init {`: `pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:2270` ? `init {`: `player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:2588` ? `init {`: `runCatching { player.volume = vol }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:2590` ? `init {`: `runCatching { nativeAudioEngine.get().setOutputVolume(if (bitPerfectEnabled) 1f else vol) }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3047` ? `internal fun startResolvedQueuePlayback(`: `if (playWhenReady) player.play() else player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3107` ? `internal fun startResolvedQueuePlayback(`: `if (playWhenReady) player.play() else player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3335` ? `fun resume() = onMain {`: `exclusiveUsbOutput.setPaused(false)`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3402` ? `@OptIn(UnstableApi::class)`: `fun pause() = pauseInternal(focusInitiated = false)`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3424` ? `private fun pauseInternal(focusInitiated: Boolean, zeroVolumeInitiated: Boolean = false) {`: `exclusiveUsbOutput.setPaused(true)`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3425` ? `private fun pauseInternal(focusInitiated: Boolean, zeroVolumeInitiated: Boolean = false) {`: `if (isCasting) castPlayback?.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3434` ? `private fun pauseInternal(focusInitiated: Boolean, zeroVolumeInitiated: Boolean = false) {`: `outgoingPlayer?.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3435` ? `private fun pauseInternal(focusInitiated: Boolean, zeroVolumeInitiated: Boolean = false) {`: `if (playerDelegate.isInitialized()) player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3456` ? `val request = audioFocusRequest`: `?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3462` ? `val result = synchronized(audioFocusLock) {`: `runCatching { manager.requestAudioFocus(request) }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3474` ? `private fun abandonMediaAudioFocus() {`: `audioFocusRequest?.let { request -> manager.abandonAudioFocusRequest(request) }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3511` ? `private fun restoreAfterAudioFocus() {`: `if (playerDelegate.isInitialized()) runCatching { player.volume = level }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3531` ? `private fun setDucked(ducked: Boolean) {`: `runCatching { player.volume = duckTarget }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3535` ? `private fun setDucked(ducked: Boolean) {`: `runCatching { player.volume = level }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3546` ? `fun setAppVolume(volume: Float) = onMain {`: `castPlayback?.setVolume(clamped)`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3552` ? `fun setAppVolume(volume: Float) = onMain {`: `runCatching { player.volume = clamped }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3554` ? `fun setAppVolume(volume: Float) = onMain {`: `runCatching { nativeAudioEngine.get().setOutputVolume(if (bitPerfectEnabled) 1f else clamped) }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3569` ? `fun togglePlayPause() = onMain {`: `if (_state.value.isPlaying || _state.value.isBuffering) pause() else resume()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3573` ? `fun togglePlayPause() = onMain {`: `pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:3594` ? `fun togglePlayPause() = onMain {`: `if (playing) pause() else resume()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:5643` ? `@MainThread`: `val musicActive = directOutputBypass || runCatching { audioManager?.isMusicActive == true }.getOrDefault(true)`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:5953` ? `internal fun scheduleUnavailableMediaSkip(`: `player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:5958` ? `internal fun scheduleUnavailableMediaSkip(`: `player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:5972` ? `internal fun scheduleUnavailableMediaSkip(`: `player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:5983` ? `internal fun scheduleUnavailableMediaSkip(`: `player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:6008` ? `internal fun scheduleUnavailableMediaSkip(`: `player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:6044` ? `internal fun scheduleUnavailableMediaSkip(`: `player.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:8074` ? `internal fun scheduleQualityUpgrade(`: `player.volume = prevVolume * i / HOT_SWAP_INPLACE_FADE_STEPS`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:8078` ? `internal fun scheduleQualityUpgrade(`: `player.volume = prevVolume`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:8098` ? `internal fun scheduleQualityUpgrade(`: `runCatching { player.volume = prevVolume * i / HOT_SWAP_INPLACE_FADE_STEPS }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:8102` ? `internal fun scheduleQualityUpgrade(`: `runCatching { player.volume = prevVolume }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:8396` ? `@MainThread`: `standby.volume = 0f`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:8400` ? `@MainThread`: `standby.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:8555` ? `@MainThread`: `standby.volume = targetVolume * progress`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:8556` ? `@MainThread`: `live.volume = targetVolume * (1f - progress)`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:8560` ? `@MainThread`: `if (player === standby) standby.volume = appVolume`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayer.kt:9191` ? `@MainThread`: `exclusiveUsbOutput.setPaused(!player.playWhenReady)`

### app/src/main/java/com/lastwave/app/playback/MusicPlayerAutomix.kt

- `app/src/main/java/com/lastwave/app/playback/MusicPlayerAutomix.kt:181` ? `@MainThread`: `player.volume = appVolume`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayerAutomix.kt:219` ? `@MainThread`: `standby.volume = 0f`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayerAutomix.kt:226` ? `@MainThread`: `standby.pause()`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayerAutomix.kt:289` ? `@MainThread`: `player.volume = inGain`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayerAutomix.kt:290` ? `@MainThread`: `outgoing.volume = outGain`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayerAutomix.kt:450` ? `@MainThread`: `outgoing.volume = 1f`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayerAutomix.kt:451` ? `@MainThread`: `standby.volume = 0f`

### app/src/main/java/com/lastwave/app/playback/MusicPlayerUsb.kt

- `app/src/main/java/com/lastwave/app/playback/MusicPlayerUsb.kt:451` ? `internal fun MusicPlayer.manageDacSystemVolume(engaged: Boolean) {`: `runCatching { manager.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0) }`
- `app/src/main/java/com/lastwave/app/playback/MusicPlayerUsb.kt:528` ? `val playerUnity = if (initialized) {`: `runCatching { player.volume == 1f }.getOrDefault(true)`

### app/src/main/java/com/lastwave/app/playback/NativeAudioEngine.kt

- `app/src/main/java/com/lastwave/app/playback/NativeAudioEngine.kt:129` ? `@Singleton`: `internal fun setOutputVolume(volume: Float) {`

### app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt

- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:641` ? `override fun play() {`: `exclusiveUsb?.setPaused(false)`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1359` ? `private fun tryConfigureInternalDirect(format: Format): Boolean {`: `runCatching { enhancedDelegate.pause() }`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1360` ? `private fun tryConfigureInternalDirect(format: Format): Boolean {`: `runCatching { fallbackDelegate.pause() }`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1564` ? `private fun tryConfigureExclusiveUsb(format: Format): Boolean {`: `runCatching { enhancedDelegate.pause() }`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1565` ? `private fun tryConfigureExclusiveUsb(format: Format): Boolean {`: `runCatching { fallbackDelegate.pause() }`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1875` ? `class NativeProcessingAudioSink(`: `override fun setVolume(volume: Float) {`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1880` ? `override fun setVolume(volume: Float) {`: `exclusiveUsb?.setVolume(volume)`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1888` ? `override fun setVolume(volume: Float) {`: `enhancedDelegate.setVolume(forwarded)`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1889` ? `override fun setVolume(volume: Float) {`: `fallbackDelegate.setVolume(forwarded)`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1905` ? `private fun syncDelegateVolume() {`: `runCatching { enhancedDelegate.setVolume(forwarded) }`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1906` ? `private fun syncDelegateVolume() {`: `runCatching { fallbackDelegate.setVolume(forwarded) }`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1909` ? `class NativeProcessingAudioSink(`: `override fun pause() {`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1920` ? `override fun pause() {`: `internalDirect?.pause()`
- `app/src/main/java/com/lastwave/app/playback/NativeProcessingAudioSink.kt:1923` ? `override fun pause() {`: `activeDelegate.pause()`

### app/src/main/java/com/lastwave/app/playback/QualcommDirectStream.kt

- `app/src/main/java/com/lastwave/app/playback/QualcommDirectStream.kt:84` ? `class QualcommDirectStream(private val packageName: String) {`: `fun pause() {`

### app/src/main/java/com/lastwave/app/playback/ZeroVolumePlaybackObserver.kt

- `app/src/main/java/com/lastwave/app/playback/ZeroVolumePlaybackObserver.kt:105` ? `fun onVolumeChanged(`: `am.setStreamVolume(AudioManager.STREAM_MUSIC, tenPercentVolume, 0)`
- `app/src/main/java/com/lastwave/app/playback/ZeroVolumePlaybackObserver.kt:156` ? `override fun onReceive(c: Context?, intent: Intent?) {`: `if (intent?.action == "android.media.VOLUME_CHANGED_ACTION") {`
- `app/src/main/java/com/lastwave/app/playback/ZeroVolumePlaybackObserver.kt:162` ? `fun register() {`: `val filter = IntentFilter("android.media.VOLUME_CHANGED_ACTION")`

### app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt

- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:142` ? `fun setTransportPaused(paused: Boolean) {`: `active.outgoing.pause()`
- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:143` ? `fun setTransportPaused(paused: Boolean) {`: `active.incoming.pause()`
- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:284` ? `private fun start(outgoing: ExoPlayer, incoming: ExoPlayer, plan: MixPlan, startIn: Long) {`: `incoming.volume = 0f`
- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:359` ? `private suspend fun run(active: Session) {`: `outgoing.volume = if (outgoingDone) 0f else (outGain * trim * baseVolume).coerceAtMost(1f)`
- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:360` ? `private suspend fun run(active: Session) {`: `incoming.volume = (inGain * trim * baseVolume).coerceAtMost(1f)`
- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:390` ? `private fun complete(active: Session) {`: `active.incoming.volume = baseVolume`
- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:426` ? `fun endTransition() {`: `active.incoming.volume = baseVolume`
- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:435` ? `fun endTransition() {`: `active.outgoing.volume = baseVolume`
- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:452` ? `private fun silence(deck: ExoPlayer) {`: `deck.volume = 0f`
- `app/src/main/java/com/lastwave/app/playback/automix/engine/DualDeckTransportCoordinator.kt:453` ? `private fun silence(deck: ExoPlayer) {`: `deck.pause()`

### app/src/main/java/com/lastwave/app/playback/cast/CastPlayback.kt

- `app/src/main/java/com/lastwave/app/playback/cast/CastPlayback.kt:130` ? `fun load(snapshot: MusicPlayerState, autoplay: Boolean = true) {`: `if (!requestedPlaying) remote.pause()`
- `app/src/main/java/com/lastwave/app/playback/cast/CastPlayback.kt:152` ? `internal class CastPlayback(`: `fun pause() {`
- `app/src/main/java/com/lastwave/app/playback/cast/CastPlayback.kt:154` ? `fun pause() {`: `client?.pause()`
- `app/src/main/java/com/lastwave/app/playback/cast/CastPlayback.kt:169` ? `internal class CastPlayback(`: `fun setVolume(volume: Float) {`
- `app/src/main/java/com/lastwave/app/playback/cast/CastPlayback.kt:172` ? `fun setVolume(volume: Float) {`: `s.setVolume(volume.toDouble().coerceIn(0.0, 1.0))`

### app/src/main/java/com/lastwave/app/playback/jam/JamPlaybackSync.kt

- `app/src/main/java/com/lastwave/app/playback/jam/JamPlaybackSync.kt:263` ? `private fun enforceLive(session: JamSessionState.Active) {`: `musicPlayer.pause()`
- `app/src/main/java/com/lastwave/app/playback/jam/JamPlaybackSync.kt:300` ? `private fun handleRemoteEvent(event: RemotePlaybackEvent, session: JamSessionState.Active) {`: `musicPlayer.pause()`
- `app/src/main/java/com/lastwave/app/playback/jam/JamPlaybackSync.kt:374` ? `private fun applyTrackChange(remoteTrack: TrackInfoPayload, positionMs: Long, isPlaying: Boolean) {`: `musicPlayer.pause()`

### app/src/main/java/com/lastwave/app/sync/PhoneWearableBridge.kt

- `app/src/main/java/com/lastwave/app/sync/PhoneWearableBridge.kt:269` ? `override suspend fun command(command: PlaybackCommand): Unit = withContext(Dispatchers.Main.immediate) {`: `PlaybackCommand.Action.PAUSE -> player.pause()`
- `app/src/main/java/com/lastwave/app/sync/PhoneWearableBridge.kt:282` ? `override suspend fun command(command: PlaybackCommand): Unit = withContext(Dispatchers.Main.immediate) {`: `audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC,`
- `app/src/main/java/com/lastwave/app/sync/PhoneWearableBridge.kt:286` ? `override suspend fun command(command: PlaybackCommand): Unit = withContext(Dispatchers.Main.immediate) {`: `audioManager.setStreamVolume(AudioManager.STREAM_MUSIC,`

### app/src/main/java/com/lastwave/app/widget/WidgetActions.kt

- `app/src/main/java/com/lastwave/app/widget/WidgetActions.kt:106` ? `val succeeded = runCatching {`: `if (isCurrentlyPlaying) controller.transportControls.pause()`

### app/src/main/java/com/lastwave/app/widget/wave/WaveWidgetActions.kt

- `app/src/main/java/com/lastwave/app/widget/wave/WaveWidgetActions.kt:294` ? `private fun dispatchController(context: Context, action: String, queueIndex: Int?): Boolean {`: `PlaybackState.STATE_PLAYING, PlaybackState.STATE_BUFFERING -> controller.transportControls.pause()`

### wear/src/main/java/com/lastwave/wear/playback/WatchPlaybackController.kt

- `wear/src/main/java/com/lastwave/wear/playback/WatchPlaybackController.kt:47` ? `internal class WatchPlaybackController(`: `fun pause() = scope.launch { connect()?.pause() }`
- `wear/src/main/java/com/lastwave/wear/playback/WatchPlaybackController.kt:62` ? `fun togglePlayPause() = scope.launch {`: `connect()?.let { if (it.isPlaying) it.pause() else it.play() }`
- `wear/src/main/java/com/lastwave/wear/playback/WatchPlaybackController.kt:78` ? `fun adjustVolume(delta: Float) {`: `audioManager.adjustStreamVolume(`
- `wear/src/main/java/com/lastwave/wear/playback/WatchPlaybackController.kt:85` ? `internal class WatchPlaybackController(`: `fun setVolume(fraction: Float) {`
- `wear/src/main/java/com/lastwave/wear/playback/WatchPlaybackController.kt:87` ? `fun setVolume(fraction: Float) {`: `audioManager.setStreamVolume(`
