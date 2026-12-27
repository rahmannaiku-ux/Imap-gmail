package app.imapmail.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.ClickableText
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.imapmail.data.MailImages
import app.imapmail.data.MailLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Everything the renderer needs from the screen: policy, file lookup, link handling. */
class MailEnv(
    val allowRemote: Boolean,
    /** Maps a `cid:` or relative image reference to a saved file, or null. */
    val local: (String) -> File?,
    val onLink: (String) -> Unit,
    val mutedColor: Color,
)

private const val URL_TAG = "URL"

/**
 * Draws a laid-out email natively. Text, tables, quotes and images are ordinary Compose content, so
 * the message shares the app's scroll, theme and selection behaviour: nothing is rendered by a browser.
 */
@Composable
fun MailBodyView(doc: MailLayout.Doc, env: MailEnv, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        Blocks(doc.blocks, env)
    }
}

@Composable
private fun Blocks(blocks: List<MailLayout.Block>, env: MailEnv) {
    for (b in blocks) BlockView(b, env, wrap = false, fillHeight = false)
}

@Composable
private fun BlockView(b: MailLayout.Block, env: MailEnv, wrap: Boolean, fillHeight: Boolean) {
    Box(Modifier.padding(top = b.spaceBefore.dp, bottom = b.spaceAfter.dp)) {
        when (b) {
            is MailLayout.Para -> ParaView(b, env)
            is MailLayout.Img -> ImgView(b, env)
            is MailLayout.Rule -> HorizontalDivider(color = Color(b.color))
            is MailLayout.Box -> BoxView(b, env, wrap, fillHeight)
        }
    }
}

// ---------------------------------------------------------------------- text

private fun annotate(p: MailLayout.Para): AnnotatedString = buildAnnotatedString {
    for (r in p.runs) {
        val decoration = when {
            r.underline && r.strike -> TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))
            r.underline -> TextDecoration.Underline
            r.strike -> TextDecoration.LineThrough
            else -> null
        }
        val span = SpanStyle(
            color = Color(r.color),
            fontSize = r.sizePx.sp,
            fontWeight = if (r.bold) FontWeight.Bold else null,
            fontStyle = if (r.italic) FontStyle.Italic else null,
            fontFamily = if (r.mono) FontFamily.Monospace else null,
            textDecoration = decoration,
            background = if (r.background != 0) Color(r.background) else Color.Unspecified,
        )
        val href = r.href
        if (href != null) pushStringAnnotation(URL_TAG, href)
        withStyle(span) { append(r.text) }
        if (href != null) pop()
    }
}

@Composable
private fun ParaView(p: MailLayout.Para, env: MailEnv) {
    val text = remember(p) { annotate(p) }
    val style = remember(p) {
        TextStyle(
            textAlign = when (p.align) {
                1 -> TextAlign.Center
                2 -> TextAlign.End
                else -> TextAlign.Start
            },
            lineHeight = p.lineHeightPx.sp,
        )
    }
    ClickableText(
        text = text,
        style = style,
        modifier = Modifier.fillMaxWidth(),
        onClick = { offset ->
            text.getStringAnnotations(URL_TAG, offset, offset).firstOrNull()?.let { env.onLink(it.item) }
        },
    )
}

// ---------------------------------------------------------------------- images

@Composable
private fun ImgView(img: MailLayout.Img, env: MailEnv) {
    val w = img.widthPx
    val h = img.heightPx
    // 1x1 / 2x2 images are tracking pixels or spacers: nothing to show.
    if (w != null && h != null && w <= 2f && h <= 2f) return

    val density = LocalContext.current.resources.displayMetrics.density
    val remote = remember(img.src) { MailImages.isRemote(img.src) }
    val allowed = !remote || env.allowRemote
    val bitmap by produceState<ImageBitmap?>(null, img.src, allowed) {
        value = if (!allowed) {
            null
        } else {
            withContext(Dispatchers.IO) {
                val reqWidth = ((w ?: 600f) * density).toInt().coerceIn(64, 2048)
                MailImages.load(img.src, reqWidth, env.local, env.allowRemote)?.asImageBitmap()
            }
        }
    }
    val bmp = bitmap
    val alignment = when (img.align) {
        1 -> Alignment.TopCenter
        2 -> Alignment.TopEnd
        else -> Alignment.TopStart
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = alignment) {
        if (bmp != null) {
            val maxWidth = w ?: bmp.width.toFloat()
            val pct = img.widthPct
            var mod: Modifier = if (pct != null) {
                Modifier.fillMaxWidth((pct / 100f).coerceIn(0.02f, 1f))
            } else {
                Modifier.widthIn(max = maxWidth.dp).fillMaxWidth()
            }
            // The decoded bitmap decides the shape, so width/height attributes can never distort it.
            mod = mod.aspectRatio(bmp.width.toFloat() / bmp.height.toFloat())
            val href = img.href
            if (href != null) mod = mod.clickable { env.onLink(href) }
            Image(
                bitmap = bmp,
                contentDescription = img.alt.ifEmpty { null },
                contentScale = ContentScale.Fit,
                modifier = mod,
            )
        } else if (!allowed && img.alt.isNotBlank()) {
            // Remote image not loaded yet: show its description, never a broken-image icon.
            Text(img.alt, color = env.mutedColor, fontSize = 13.sp)
        }
    }
}

// ---------------------------------------------------------------------- boxes and tables

@Composable
private fun BoxView(b: MailLayout.Box, env: MailEnv, wrap: Boolean, fillHeight: Boolean) {
    var mod: Modifier = Modifier
    if (b.marginLeft > 0f) mod = mod.padding(start = b.marginLeft.dp)
    val maxW = b.maxWidthPx
    if (maxW != null) mod = mod.widthIn(max = maxW.dp)
    if (!b.fit && !wrap) {
        val pct = b.widthPct
        mod = if (pct != null) mod.fillMaxWidth((pct / 100f).coerceIn(0.05f, 1f)) else mod.fillMaxWidth()
    }
    if (fillHeight) mod = mod.fillMaxHeight()
    if (b.background != 0) mod = mod.background(Color(b.background))
    val border = b.border
    if (border != null) {
        mod = mod.drawBehind {
            border.left?.let { drawRect(Color(it.color), Offset.Zero, Size(it.widthPx.dp.toPx(), size.height)) }
            border.top?.let { drawRect(Color(it.color), Offset.Zero, Size(size.width, it.widthPx.dp.toPx())) }
            border.right?.let {
                val w = it.widthPx.dp.toPx()
                drawRect(Color(it.color), Offset(size.width - w, 0f), Size(w, size.height))
            }
            border.bottom?.let {
                val w = it.widthPx.dp.toPx()
                drawRect(Color(it.color), Offset(0f, size.height - w), Size(size.width, w))
            }
        }
    }
    mod = mod.padding(start = b.padLeft.dp, top = b.padTop.dp, end = b.padRight.dp, bottom = b.padBottom.dp)

    val rows = b.rows
    val content: @Composable () -> Unit = {
        Column(mod) {
            if (rows != null) {
                for (row in rows) RowView(row, env)
            } else {
                Blocks(b.children, env)
            }
        }
    }
    if (b.center || b.fit) {
        val alignment = when {
            b.center -> Alignment.TopCenter
            b.fitAlign == 1 -> Alignment.TopCenter
            b.fitAlign == 2 -> Alignment.TopEnd
            else -> Alignment.TopStart
        }
        Box(Modifier.fillMaxWidth(), contentAlignment = alignment) { content() }
    } else {
        content()
    }
}

@Composable
private fun RowView(row: MailLayout.TRow, env: MailEnv) {
    if (!row.horizontal) {
        Column(Modifier.fillMaxWidth()) {
            for (c in row.cells) BlockView(c.box, env, wrap = false, fillHeight = false)
        }
        return
    }
    // Backgrounds must reach the bottom of the row, which needs equal-height cells.
    val equalHeight = row.cells.any { it.box.background != 0 }
    Row(
        Modifier.fillMaxWidth().then(if (equalHeight) Modifier.height(IntrinsicSize.Min) else Modifier),
    ) {
        for (c in row.cells) {
            val vertical = when (c.valign) {
                1 -> Alignment.CenterVertically
                2 -> Alignment.Bottom
                else -> Alignment.Top
            }
            var m: Modifier = if (c.weight > 0f) Modifier.weight(c.weight) else Modifier
            if (!equalHeight) m = m.align(vertical)
            Box(m) {
                BlockView(c.box, env, wrap = c.weight <= 0f, fillHeight = equalHeight)
            }
        }
    }
}
