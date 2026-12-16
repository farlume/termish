package dev.termish.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import dev.termish.ssh.SftpSession
import dev.termish.ui.theme.Sizes
import dev.termish.ui.theme.Spacing
import dev.termish.util.monospaceFontFamily

private const val AUDIO_SKIP_MILLIS = 10_000L
private const val AUDIO_ARTWORK_ALPHA = 0.14f

internal val AUDIO_PLAYBACK_SPEEDS = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

internal data class SftpAudioPlaybackState(
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = true,
    val isEnded: Boolean = false,
    val positionMillis: Long = 0L,
    val durationMillis: Long = 0L,
    val speed: Float = 1.0f,
)

internal interface SftpAudioController {
    val state: SftpAudioPlaybackState

    fun togglePlayPause()

    fun seekTo(positionMillis: Long)

    fun setSpeed(speed: Float)
}

/** 原生音频引擎：按需读取 SFTP 音频流，离开页面释放连接，后台暂停，进度由会话保存。 */
@Composable
internal expect fun rememberSftpAudioController(
    session: SftpSession,
    remotePath: String,
    initialPositionMillis: Long,
    onPositionChanged: (Long) -> Unit,
    onError: () -> Unit,
): SftpAudioController

/** 格式化音频时长（mm:ss；满 1 小时为 h:mm:ss）。 */
internal fun formatAudioDuration(millis: Long): String {
    val totalSeconds = (millis / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    val mm = minutes.toString().padStart(2, '0')
    val ss = seconds.toString().padStart(2, '0')
    return if (hours > 0L) "$hours:$mm:$ss" else "$mm:$ss"
}

/** 切换下一档播放倍速（1.0x -> 1.25x -> 1.5x -> 2.0x -> 0.75x -> 1.0x）。 */
internal fun nextAudioSpeed(current: Float): Float {
    val idx = AUDIO_PLAYBACK_SPEEDS.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }
    return if (idx < 0) 1.0f else AUDIO_PLAYBACK_SPEEDS[(idx + 1) % AUDIO_PLAYBACK_SPEEDS.size]
}

internal fun formatAudioSpeed(speed: Float): String =
    when {
        kotlin.math.abs(speed - 1.0f) < 0.01f -> "1x"
        kotlin.math.abs(speed - 2.0f) < 0.01f -> "2x"
        kotlin.math.abs(speed - 1.5f) < 0.01f -> "1.5x"
        kotlin.math.abs(speed - 1.25f) < 0.01f -> "1.25x"
        kotlin.math.abs(speed - 0.75f) < 0.01f -> "0.75x"
        else -> "${speed}x"
    }

/** SFTP 音频播放器 UI：双端共享 Material 3 控件，底层复用原生 SFTP 流式播放引擎。 */
@Composable
fun SftpAudioPlayer(
    session: SftpSession,
    remotePath: String,
    fileName: String,
    fileSizeBytes: Long,
    initialPositionMillis: Long,
    onPositionChanged: (Long) -> Unit,
    onError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val s = LocalAppStrings.current
    val controller =
        rememberSftpAudioController(
            session = session,
            remotePath = remotePath,
            initialPositionMillis = initialPositionMillis,
            onPositionChanged = onPositionChanged,
            onError = onError,
        )
    val playback = controller.state
    var dragging by remember(remotePath) { mutableStateOf(false) }
    var dragFraction by remember(remotePath) { mutableStateOf(0f) }

    val duration = playback.durationMillis.coerceAtLeast(0L)
    val livePosition =
        if (duration > 0L) {
            playback.positionMillis.coerceIn(0L, duration)
        } else {
            playback.positionMillis.coerceAtLeast(0L)
        }
    val sliderFraction =
        when {
            dragging -> dragFraction
            duration > 0L -> (livePosition.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
            else -> 0f
        }
    val shownPosition = if (dragging && duration > 0L) (dragFraction * duration).toLong() else livePosition
    val audioTint = fileKindColor(SftpFileKind.AUDIO)
    val ext = extensionOf(fileName).uppercase()
    val metaLine =
        listOfNotNull(
            ext.takeIf { it.isNotEmpty() },
            formatSize(fileSizeBytes).takeIf { fileSizeBytes > 0L },
        ).joinToString(" · ")

    Box(
        modifier = modifier.fillMaxSize().padding(horizontal = Spacing.Xl, vertical = Spacing.Lg),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = Sizes.AudioPlayerMaxWidth).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(Sizes.AudioArtwork)
                        .clip(CircleShape)
                        .background(audioTint.copy(alpha = AUDIO_ARTWORK_ALPHA)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.MusicNote,
                    contentDescription = null,
                    tint = audioTint,
                    modifier = Modifier.size(Sizes.AudioArtworkIcon),
                )
            }
            Spacer(Modifier.height(Spacing.Xl))
            Text(
                text = fileName,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (metaLine.isNotEmpty()) {
                Spacer(Modifier.height(Spacing.Xs))
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.labelMedium,
                    fontFamily = monospaceFontFamily(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(Spacing.Xxl))
            Slider(
                value = sliderFraction,
                onValueChange = { value ->
                    dragging = true
                    dragFraction = value.coerceIn(0f, 1f)
                },
                onValueChangeFinished = {
                    if (duration > 0L) {
                        controller.seekTo((dragFraction * duration).toLong())
                    }
                    dragging = false
                },
                enabled = duration > 0L,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = formatAudioDuration(shownPosition),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = monospaceFontFamily(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = if (duration > 0L) formatAudioDuration(duration) else "--:--",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = monospaceFontFamily(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(Spacing.Xl))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = { controller.setSpeed(nextAudioSpeed(playback.speed)) },
                    modifier = Modifier.widthIn(min = Sizes.TouchTarget),
                ) {
                    Text(
                        text = formatAudioSpeed(playback.speed),
                        style = MaterialTheme.typography.labelLarge,
                        fontFamily = monospaceFontFamily(),
                    )
                }
                IconButton(
                    onClick = { controller.seekTo((livePosition - AUDIO_SKIP_MILLIS).coerceAtLeast(0L)) },
                    modifier = Modifier.size(Sizes.TouchTarget),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Replay10,
                        contentDescription = s.sftpAudioRewind,
                        modifier = Modifier.size(Sizes.AudioControlIcon),
                    )
                }
                FilledIconButton(
                    onClick = { controller.togglePlayPause() },
                    modifier = Modifier.size(Sizes.AudioPlayButton),
                    colors =
                        IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                ) {
                    if (playback.isBuffering && !playback.isPlaying) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(Sizes.IconMedium),
                            color = MaterialTheme.colorScheme.onPrimary,
                            strokeWidth = Sizes.AgentTimelineLineWidth,
                        )
                    } else {
                        Icon(
                            imageVector = if (playback.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (playback.isPlaying) s.sftpAudioPause else s.sftpAudioPlay,
                            modifier = Modifier.size(Sizes.AudioControlIcon),
                        )
                    }
                }
                IconButton(
                    onClick = {
                        val target =
                            if (duration > 0L) {
                                (livePosition + AUDIO_SKIP_MILLIS).coerceAtMost(duration)
                            } else {
                                livePosition + AUDIO_SKIP_MILLIS
                            }
                        controller.seekTo(target)
                    },
                    modifier = Modifier.size(Sizes.TouchTarget),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Forward10,
                        contentDescription = s.sftpAudioForward,
                        modifier = Modifier.size(Sizes.AudioControlIcon),
                    )
                }
                // 与左侧倍速按钮对称，保证播放按钮严格居中。
                Spacer(Modifier.size(Sizes.TouchTarget))
            }
        }
    }
}
