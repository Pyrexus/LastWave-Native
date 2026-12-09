package com.lastwave.app.playback

import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.audio.AudioFocusRequestCompat
import androidx.media3.common.audio.AudioManagerCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Exclusive outputs bypass Android's automatic AudioTrack ducking. */
@OptIn(UnstableApi::class)
internal class CustomOutputAudioFocus(
    private val audioManager: AudioManager?,
    private val onSuppressionChanged: (Boolean) -> Unit,
    private val onPause: () -> Unit,
    private val onResume: () -> Unit,
    private val onVolumeMultiplier: (Float) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ramp: Job? = null
    private var volumeMultiplier = 1f
    private var held = false
    private var resumeOnGain = false
    private var pausingForFocus = false
    private val request = AudioFocusRequestCompat.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
        )
        // Request callbacks: the platform cannot duck usbdevfs or MMAP output itself.
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener(::onFocusChanged, Handler(Looper.getMainLooper()))
        .build()

    fun onPlaybackIntent(playing: Boolean) {
        if (pausingForFocus) return
        if (!playing) {
            abandon()
        } else if (!held || resumeOnGain) {
            val manager = audioManager
            held = manager != null && runCatching {
                AudioManagerCompat.requestAudioFocus(manager, request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }.getOrDefault(false)
            if (held) {
                resumeOnGain = false
                onSuppressionChanged(false)
            } else {
                resumeOnGain = false
                onPause()
                onSuppressionChanged(false)
            }
        }
    }

    fun abandon() {
        resumeOnGain = false
        if (held) audioManager?.let { manager ->
            runCatching { AudioManagerCompat.abandonAudioFocusRequest(manager, request) }
        }
        held = false
        ramp?.cancel()
        volumeMultiplier = 1f
        onVolumeMultiplier(1f)
        onSuppressionChanged(false)
    }

    private fun onFocusChanged(change: Int) {
        if (!held) return
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                val resume = resumeOnGain
                resumeOnGain = false
                onSuppressionChanged(false)
                rampVolume(1f)
                if (resume) onResume()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> rampVolume(0.2f)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                resumeOnGain = true
                pausingForFocus = true
                try {
                    onSuppressionChanged(true)
                    onPause()
                } finally {
                    pausingForFocus = false
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                pausingForFocus = true
                try { onPause() } finally { pausingForFocus = false }
                abandon()
            }
        }
    }

    private fun rampVolume(target: Float) {
        ramp?.cancel()
        val start = volumeMultiplier
        ramp = scope.launch {
            repeat(10) { step ->
                volumeMultiplier = start + (target - start) * (step + 1) / 10f
                onVolumeMultiplier(volumeMultiplier)
                delay(15)
            }
        }
    }
}
