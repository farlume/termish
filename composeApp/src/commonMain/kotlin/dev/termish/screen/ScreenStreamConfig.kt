package dev.termish.screen

internal data class ScreenStreamConfig(
    val fps: Int,
    val quality: Int,
    val display: Int,
    val sharp: Boolean,
) {
    init {
        require(fps in 1..120 && quality in 0..3 && display in 1..8)
    }

    // Do not expose a half-written file to an encoder racing an adaptive restart.
    fun writeCommand(): String =
        """
        umask 077
        cfg="${'$'}HOME/.termish-screen.conf"
        tmp=${'$'}(mktemp "${'$'}cfg.XXXXXXXX") || exit 1
        printf 'fps=%d\nscale=%s\ndisplay=%d\nsharp_text=%d\ncodec=h264\n' $fps '${ScreenSession.scaleForQuality(quality)}' $display ${if (sharp) 1 else 0} > "${'$'}tmp" &&
          mv -f "${'$'}tmp" "${'$'}cfg" && echo SCREEN_CONFIG_OK || { rm -f "${'$'}tmp"; exit 1; }
        """.trimIndent()
}

internal fun ScreenUiState.readStreamSettings(output: String) {
    fun field(name: String) =
        output
            .lineSequence()
            .lastOrNull { it.startsWith("$name:") }
            ?.substringAfter(':')
            ?.trim()
    val (fps, scale) = ScreenSession.parseStreamCfg(output)
    streamFps = fps?.takeIf { it in 1..120 } ?: 30
    if (preferredStreamFps == 0) preferredStreamFps = streamFps
    streamQuality = ScreenSession.qualityIndexFor(scale.orEmpty())
    macDesktop = field("SCREEN_OS") == "Darwin"
    displayCount = field("SCREEN_DISPLAYS")?.toIntOrNull()?.takeIf { it in 1..8 } ?: 1
    displayIndex = field("SCREEN_CFG_DISPLAY")?.toIntOrNull()?.takeIf { it in 1..displayCount } ?: 1
    sharpText = field("SCREEN_CFG_SHARP") in listOf("1", "true")
}
