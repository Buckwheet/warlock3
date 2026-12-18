package warlockfe.warlock3.compose.ui.webui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

data class LichWebUiColors(
    val background: Color,
    val surface: Color,
    val border: Color,
    val text: Color,
    val mutedText: Color,
    val accent: Color,
    val inputBackground: Color,
    val errorBackground: Color,
    val errorText: Color,
) {
    val scrollbarTrack: Color get() = border.copy(alpha = 0.35f)
    val scrollbarThumb: Color get() = mutedText.copy(alpha = 0.7f)
}

object LichWebUiTheme {
    val dark =
        LichWebUiColors(
            background = Color(0xFF1E1F22),
            surface = Color(0xFF2B2D30),
            border = Color(0xFF3F4247),
            text = Color(0xFFE6E8EB),
            mutedText = Color(0xFF9DA3AE),
            accent = Color(0xFF3574F0),
            inputBackground = Color(0xFF232529),
            errorBackground = Color(0xFF4D2025),
            errorText = Color(0xFFFFB4AB),
        )

    val light =
        LichWebUiColors(
            background = Color(0xFFF7F8FA),
            surface = Color(0xFFFFFFFF),
            border = Color(0xFFD0D4DA),
            text = Color(0xFF1F2328),
            mutedText = Color(0xFF5C6470),
            accent = Color(0xFF3574F0),
            inputBackground = Color(0xFFFFFFFF),
            errorBackground = Color(0xFFFFE0E0),
            errorText = Color(0xFF8C1D18),
        )
}

val LocalLichWebUiColors = staticCompositionLocalOf { LichWebUiTheme.dark }

@Composable
internal fun WebUiVerticalScrollColumn(
    modifier: Modifier = Modifier,
    scrollModifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    colors: LichWebUiColors = LocalLichWebUiColors.current,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrollState = rememberScrollState()
    Box(modifier = modifier) {
        Column(
            modifier =
                scrollModifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(contentPadding),
            verticalArrangement = verticalArrangement,
            content = content,
        )
        WebUiScrollbar(
            scrollState = scrollState,
            colors = colors,
            modifier = Modifier.matchParentSize().testTag("webui-scrollbar"),
        )
    }
}

@Composable
private fun WebUiScrollbar(
    scrollState: ScrollState,
    colors: LichWebUiColors,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val max = scrollState.maxValue
        val viewport = size.height
        if (max <= 0 || viewport <= 0f) return@Canvas
        val trackWidth = 6.dp.toPx()
        val margin = 2.dp.toPx().coerceAtMost(viewport * 0.05f)
        val trackHeight = (viewport - margin * 2).coerceAtLeast(0f)
        if (trackHeight <= 0f) return@Canvas
        val trackLeft = size.width - trackWidth - margin
        val fraction = viewport / (viewport + max.toFloat())
        val minTravel = 2.dp.toPx().coerceAtMost(trackHeight * 0.25f)
        val maxThumb = (trackHeight - minTravel).coerceAtLeast(0f)
        if (maxThumb <= 0f) return@Canvas
        val minThumb = 24.dp.toPx().coerceAtMost(maxThumb * 0.5f)
        val thumbHeight = (trackHeight * fraction).coerceAtLeast(minThumb).coerceAtMost(maxThumb)
        val thumbTop =
            margin +
                (trackHeight - thumbHeight) *
                (scrollState.value.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        val radius = CornerRadius(trackWidth / 2f)
        drawRoundRect(
            color = colors.scrollbarTrack,
            topLeft = Offset(trackLeft, margin),
            size = Size(trackWidth, trackHeight),
            cornerRadius = radius,
        )
        drawRoundRect(
            color = colors.scrollbarThumb,
            topLeft = Offset(trackLeft, thumbTop),
            size = Size(trackWidth, thumbHeight),
            cornerRadius = radius,
        )
    }
}
