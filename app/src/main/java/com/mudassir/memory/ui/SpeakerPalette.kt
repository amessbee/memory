package com.mudassir.memory.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import com.mudassir.memory.ml.SpeakerLabels

/** Colours for voices, chosen to stay apart from each other and readable in light and dark themes. */
object SpeakerPalette {
    val colors = listOf(
        Color(0xFF2196F3), // blue
        Color(0xFFFF5722), // deep orange
        Color(0xFF4CAF50), // green
        Color(0xFFAB47BC), // purple
        Color(0xFFFFB300), // amber
        Color(0xFF00BCD4), // cyan
        Color(0xFFEC407A), // pink
        Color(0xFF8D6E63), // brown
        Color(0xFFAFB42B), // olive
        Color(0xFF5C6BC0), // indigo
        Color(0xFF26A69A), // teal
        Color(0xFFE53935), // red
    )

    /** Colour for a [SpeakerLabels] value; [selected] parts are drawn stronger. */
    fun colorFor(label: Int, selected: Boolean, scheme: ColorScheme): Color {
        val slot = SpeakerLabels.slotOf(label)
        return when {
            slot >= 0 -> colors[slot % colors.size].copy(alpha = if (selected) 1f else 0.45f)
            label == SpeakerLabels.SPEECH.toInt() -> scheme.onSurfaceVariant.copy(alpha = if (selected) 0.9f else 0.45f)
            label == SpeakerLabels.BACKGROUND.toInt() -> scheme.outline.copy(alpha = if (selected) 0.6f else 0.3f)
            // Not analysed (speaker colours off): the plain look.
            else -> if (selected) scheme.primary else scheme.onSurfaceVariant.copy(alpha = 0.55f)
        }
    }
}
