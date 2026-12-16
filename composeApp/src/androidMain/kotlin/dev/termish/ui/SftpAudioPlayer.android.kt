package dev.termish.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import dev.termish.ssh.SftpSession
import dev.termish.util.TermLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
@Composable
internal actual fun rememberSftpAudioController(
    session: SftpSession,
    remotePath: String,
    initialPositionMillis: Long,
    onPositionChanged: (Long) -> Unit,
    onError: () -> Unit,
): SftpAudioController {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val positionChanged = rememberUpdatedState(onPositionChanged)
    val failed = rememberUpdatedState(onError)
    val source = remember(session, remotePath) { SftpVideoSource { session.openRead(remotePath) } }
    var playbackState by remember(source) {
        mutableStateOf(
            SftpAudioPlaybackState(
                positionMillis = initialPositionMillis.coerceAtLeast(0L),
            ),
        )
    }

    val player =
        remember(source) {
            val audioAttrs =
                AudioAttributes
                    .Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build()
            ExoPlayer
                .Builder(context)
                .setAudioAttributes(audioAttrs, true)
                .setHandleAudioBecomingNoisy(true)
                .setLoadControl(
                    DefaultLoadControl
                        .Builder()
                        .setBufferDurationsMs(5_000, 30_000, 500, 1500)
                        .setTargetBufferBytes(8 * 1024 * 1024)
                        .setPrioritizeTimeOverSizeThresholds(false)
                        .build(),
                ).build()
                .apply {
                    val uri =
                        Uri
                            .Builder()
                            .scheme("sftp-audio")
                            .authority("file")
                            .appendPath(remotePath.substringAfterLast('/'))
                            .build()
                    setMediaSource(
                        ProgressiveMediaSource
                            .Factory { SftpVideoDataSource(source) }
                            .createMediaSource(MediaItem.fromUri(uri)),
                    )
                    if (initialPositionMillis > 0L) seekTo(initialPositionMillis)
                }
        }

    fun syncState() {
        val rawDur = player.duration
        val dur = if (rawDur != C.TIME_UNSET && rawDur > 0L) rawDur else playbackState.durationMillis
        val pos = player.currentPosition.coerceAtLeast(0L)
        playbackState =
            playbackState.copy(
                isPlaying = player.isPlaying,
                isBuffering = player.playbackState == Player.STATE_BUFFERING,
                isEnded = player.playbackState == Player.STATE_ENDED,
                positionMillis = pos,
                durationMillis = dur,
                speed = player.playbackParameters.speed,
            )
    }

    DisposableEffect(player, owner) {
        val listener =
            object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    syncState()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    syncState()
                }

                override fun onPlayerError(error: PlaybackException) {
                    TermLog.w("sftp-audio") { "Playback failed: ${error.errorCodeName}" }
                    failed.value()
                }
            }
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) player.pause()
            }
        player.addListener(listener)
        owner.lifecycle.addObserver(observer)
        player.prepare()
        player.playWhenReady = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        onDispose {
            positionChanged.value(player.currentPosition.coerceAtLeast(0L))
            owner.lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.release()
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { source.release() }.onFailure { TermLog.w("sftp-audio") { "Reader cleanup failed" } }
            }
        }
    }

    LaunchedEffect(player) {
        while (true) {
            delay(250)
            syncState()
            positionChanged.value(player.currentPosition.coerceAtLeast(0L))
        }
    }

    return remember(player) {
        object : SftpAudioController {
            override val state: SftpAudioPlaybackState
                get() = playbackState

            override fun togglePlayPause() {
                if (player.playbackState == Player.STATE_ENDED) {
                    player.seekTo(0L)
                    player.play()
                } else if (player.isPlaying) {
                    player.pause()
                } else {
                    player.play()
                }
                syncState()
            }

            override fun seekTo(positionMillis: Long) {
                val target = positionMillis.coerceAtLeast(0L)
                player.seekTo(target)
                playbackState = playbackState.copy(positionMillis = target, isEnded = false)
                positionChanged.value(target)
            }

            override fun setSpeed(speed: Float) {
                player.setPlaybackSpeed(speed)
                playbackState = playbackState.copy(speed = speed)
            }
        }
    }
}
