@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package dev.termish.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.termish.ssh.SftpSession
import dev.termish.util.TermLog
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.delay
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.setActive
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.pause
import platform.AVFoundation.playImmediatelyAtRate
import platform.AVFoundation.preferredForwardBufferDuration
import platform.AVFoundation.rate
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.resourceLoader
import platform.AVFoundation.seekToTime
import platform.AVFoundation.timeControlStatus
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.Foundation.NSURL

@Composable
internal actual fun rememberSftpAudioController(
    session: SftpSession,
    remotePath: String,
    initialPositionMillis: Long,
    onPositionChanged: (Long) -> Unit,
    onError: () -> Unit,
): SftpAudioController {
    val owner = LocalLifecycleOwner.current
    val positionChanged = rememberUpdatedState(onPositionChanged)
    val failed = rememberUpdatedState(onError)
    val loader = remember(session, remotePath) { SftpVideoLoader(session, remotePath) { failed.value() } }
    var playbackState by remember(loader) {
        mutableStateOf(
            SftpAudioPlaybackState(
                positionMillis = initialPositionMillis.coerceAtLeast(0L),
            ),
        )
    }

    val player =
        remember(loader) {
            runCatching {
                val audioSession = AVAudioSession.sharedInstance()
                audioSession.setCategory(AVAudioSessionCategoryPlayback, error = null)
                audioSession.setActive(true, error = null)
            }
            val extension = remotePath.substringAfterLast('.', "mp3").lowercase()
            val asset = AVURLAsset(NSURL(string = "sftp-audio://file/audio.$extension"), null)
            asset.resourceLoader.setDelegate(loader, loader.queue)
            AVPlayer(playerItem = AVPlayerItem(asset = asset).apply { preferredForwardBufferDuration = 15.0 }).apply {
                if (initialPositionMillis > 0L) {
                    seekToTime(CMTimeMakeWithSeconds(initialPositionMillis / 1000.0, 1000))
                }
            }
        }

    fun syncState() {
        val posSec = CMTimeGetSeconds(player.currentTime())
        val posMs = if (posSec.isFinite()) (posSec * 1000.0).toLong().coerceAtLeast(0L) else playbackState.positionMillis
        val durSec = player.currentItem?.let { CMTimeGetSeconds(it.duration) } ?: Double.NaN
        val durMs = if (durSec.isFinite() && durSec > 0.0) (durSec * 1000.0).toLong() else playbackState.durationMillis
        val status = player.timeControlStatus
        val playing = status == AVPlayerTimeControlStatusPlaying || player.rate > 0f
        val buffering = status == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
        val ended = !playing && durMs > 0L && posMs >= durMs - 300L
        playbackState =
            playbackState.copy(
                isPlaying = playing,
                isBuffering = buffering,
                isEnded = ended,
                positionMillis = posMs,
                durationMillis = durMs,
            )
    }

    DisposableEffect(player, owner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) {
                    player.pause()
                    syncState()
                }
            }
        owner.lifecycle.addObserver(observer)
        if (owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            player.playImmediatelyAtRate(playbackState.speed)
        }
        onDispose {
            val seconds = CMTimeGetSeconds(player.currentTime())
            if (seconds.isFinite()) positionChanged.value((seconds * 1000.0).toLong().coerceAtLeast(0L))
            owner.lifecycle.removeObserver(observer)
            player.pause()
            player.replaceCurrentItemWithPlayerItem(null)
            loader.close()
        }
    }

    LaunchedEffect(player) {
        while (true) {
            delay(250)
            if (player.currentItem?.status == AVPlayerItemStatusFailed) {
                TermLog.w("sftp-audio") { "AVPlayer failed: ${player.currentItem?.error?.code}" }
                failed.value()
                break
            }
            syncState()
            positionChanged.value(playbackState.positionMillis)
        }
    }

    return remember(player) {
        object : SftpAudioController {
            override val state: SftpAudioPlaybackState
                get() = playbackState

            override fun togglePlayPause() {
                if (playbackState.isEnded) {
                    player.seekToTime(CMTimeMakeWithSeconds(0.0, 1000))
                    player.playImmediatelyAtRate(playbackState.speed)
                } else if (playbackState.isPlaying) {
                    player.pause()
                } else {
                    player.playImmediatelyAtRate(playbackState.speed)
                }
                syncState()
            }

            override fun seekTo(positionMillis: Long) {
                val target = positionMillis.coerceAtLeast(0L)
                player.seekToTime(CMTimeMakeWithSeconds(target / 1000.0, 1000))
                playbackState = playbackState.copy(positionMillis = target, isEnded = false)
                positionChanged.value(target)
            }

            override fun setSpeed(speed: Float) {
                playbackState = playbackState.copy(speed = speed)
                if (playbackState.isPlaying) {
                    player.playImmediatelyAtRate(speed)
                }
            }
        }
    }
}
