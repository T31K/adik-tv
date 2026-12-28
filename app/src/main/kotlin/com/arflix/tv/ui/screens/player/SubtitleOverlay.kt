package com.arflix.tv.ui.screens.player

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.arflix.tv.R
import com.arflix.tv.util.PlayerPrefsValues
import kotlinx.coroutines.delay

private val Figtree = FontFamily(Font(R.font.figtree_bold, weight = FontWeight.Bold))

/** Text height as a share of the screen at the default size: Netflix's "Medium" (47 px on 1080p). */
private const val TEXT_HEIGHT = 47f / 1080f
private const val DEFAULT_SCALE = 115f
private const val TICK_MS = 50L

/**
 * Our own subtitles, drawn like Netflix's: bold white Figtree, soft drop shadow, no outline.
 * [textNow] is asked many times per second; the text moves up while the controls are showing.
 */
@Composable
fun SubtitleOverlay(textNow: () -> String?, style: PlayerPrefsValues, controlsVisible: Boolean) {
    val text by produceState<String?>(null, textNow) {
        while (true) {
            value = textNow()
            delay(TICK_MS)
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        val lift by animateDpAsState(if (controlsVisible) maxHeight * 0.27f else maxHeight * 0.083f, label = "subtitleLift")
        val shown = text ?: return@BoxWithConstraints
        val density = LocalDensity.current
        val size = maxHeight * TEXT_HEIGHT * (style.subtitleScalePercent / DEFAULT_SCALE)
        val px = with(density) { size.toPx() }
        val fontSize = with(density) { size.toSp() }
        val base = TextStyle(
            fontFamily = Figtree,
            fontWeight = FontWeight.Bold,
            fontSize = fontSize,
            lineHeight = fontSize * 1.3f,
            textAlign = TextAlign.Center
        )
        val styled = remember(shown) { italics(shown) }
        val box = Modifier.padding(bottom = lift).widthIn(max = maxWidth * 0.8f)
        // Two passes: a wide soft glow, then the crisp text with its drop shadow.
        if (!style.subtitleBackground) {
            Text(
                styled, modifier = box, color = Color.Black, // fully covered by the pass below
                style = base.copy(shadow = Shadow(Color.Black.copy(alpha = 0.75f), Offset(px * 0.04f, px * 0.06f), px * 0.2f))
            )
        }
        Text(
            styled,
            modifier = if (style.subtitleBackground) {
                box.background(Color.Black.copy(alpha = 0.65f)).padding(horizontal = 12.dp, vertical = 4.dp)
            } else box,
            color = Color(0xFF000000L or (style.subtitleColor.toLong() and 0xFFFFFF)),
            style = base.copy(shadow = Shadow(Color.Black, Offset(px * 0.06f, px * 0.06f), px * 0.05f))
        )
    }
}

/** `<i>` tags to italic spans. */
internal fun italics(text: String): AnnotatedString = buildAnnotatedString {
    var italic = false
    for (part in text.split(Regex("(?=</?i>)"))) {
        val body = when {
            part.startsWith("<i>") -> { italic = true; part.removePrefix("<i>") }
            part.startsWith("</i>") -> { italic = false; part.removePrefix("</i>") }
            else -> part
        }
        if (italic) withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(body) } else append(body)
    }
}
