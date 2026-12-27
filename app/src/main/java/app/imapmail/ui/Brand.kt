package app.imapmail.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.imapmail.R

/** Patronora brand colours (see res/values/colors.xml). */
object Brand {
    val Emerald = Color(0xFF0B1F1A)
    val Ivory = Color(0xFFF8F6F1)
    val Teal = Color(0xFF1F6B5B)
}

/** Brand guide: the light logo on dark surfaces, the dark logo on light ones. Never the other way round. */
@Composable
private fun onLightSurface(): Boolean = MaterialTheme.colorScheme.background.luminance() > 0.5f

/** Horizontal Patronora lockup (3D symbol + wordmark). Width follows from [height]; aspect ratio is kept. */
@Composable
fun PatronoraLogo(modifier: Modifier = Modifier, height: Dp = 36.dp) {
    Image(
        painter = painterResource(if (onLightSurface()) R.drawable.logo_on_light else R.drawable.logo_on_dark),
        contentDescription = "Patronora",
        modifier = modifier.height(height),
    )
}

/** App-icon style tile: the ivory-and-gold symbol on an emerald rounded square. Same on light and dark. */
@Composable
fun PatronoraTile(modifier: Modifier = Modifier, size: Dp = 88.dp) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.24f))
            .background(Brand.Emerald),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.mark_on_dark),
            contentDescription = "Patronora",
            modifier = Modifier.height(size * 0.6f),
        )
    }
}
