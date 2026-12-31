package com.simon.harmonichackernews.ui.comments

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.simon.harmonichackernews.network.ArticleBlock
import com.simon.harmonichackernews.presentation.ArticleTranslationState
import com.simon.harmonichackernews.presentation.WebContentPolicy
import com.simon.harmonichackernews.resources.Res
import com.simon.harmonichackernews.resources.ic_translate
import com.simon.harmonichackernews.ui.LocalHarmonicUiDependencies
import com.simon.harmonichackernews.ui.common.HarmonicLoadingIndicator
import com.simon.harmonichackernews.ui.settings.SegmentedSetting
import com.simon.harmonichackernews.ui.theme.cardBackground
import org.jetbrains.compose.resources.painterResource

@Composable
internal fun ArticleTranslationCard(state: ArticleTranslationState, translate: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    var original by rememberSaveable { mutableStateOf(false) }
    var expanded by rememberSaveable { mutableStateOf(true) }
    val progress = state.progress
    val article = state.original
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(20.dp), color = colors.cardBackground) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(painterResource(Res.drawable.ic_translate), null, Modifier.size(20.dp), tint = colors.primary)
                Spacer(Modifier.width(8.dp))
                Text("Article · ${state.target}", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (article != null) {
                    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Collapse" else "Expand") }
                } else if (!state.loading && state.error == null) {
                    TextButton(onClick = translate) { Text("Translate") }
                }
            }
            if (state.loading) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HarmonicLoadingIndicator(Modifier.size(24.dp))
                    Text(if (article == null) "Reading page…" else if (progress == null) "Translating…"
                        else "Translating · ${progress.completed} of ${progress.total} paragraphs",
                        Modifier.padding(start = 8.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
            state.error?.let { message ->
                Text(message, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = translate) { Text("Retry") }
            }
            if (state.sameLanguage) Text("Already in ${state.target}", style = MaterialTheme.typography.bodySmall)
            if (expanded && article != null) {
                if (!state.sameLanguage) SegmentedSetting(
                    options = listOf(true to "Original", false to "Translation"), selected = original,
                    contentPadding = PaddingValues(vertical = 8.dp), onSelected = { original = it },
                )
                val blocks = if (original || state.sameLanguage) article.blocks else progress?.blocks.orEmpty()
                // This card is a single comment-list header. Bound its height so long articles
                // don't lay out every paragraph and load every image on each update.
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 720.dp)) {
                    items(blocks) { block -> ArticleParagraph(block) }
                }
            }
        }
    }
}

@Composable
private fun ArticleParagraph(block: ArticleBlock) {
    val links = LocalHarmonicUiDependencies.current.links
    val colors = MaterialTheme.colorScheme
    val image = WebContentPolicy.validatedHttpUrl(block.image)
    if (image != null) {
        val run = block.runs.firstOrNull()
        val destination = WebContentPolicy.validatedHttpUrl(run?.link) ?: image
        AsyncImage(image, run?.text, Modifier.fillMaxWidth().heightIn(max = 480.dp)
            .padding(vertical = 8.dp).clickable { links.open(destination) }, contentScale = ContentScale.Fit)
        return
    }
    val text = remember(block, colors, links) {
        buildAnnotatedString {
            append(block.marker)
            for (run in block.runs) {
                val start = length
                append(run.text)
                if (run.bold || run.italic || run.code) addStyle(SpanStyle(
                    fontWeight = if (run.bold) FontWeight.Bold else null,
                    fontStyle = if (run.italic) FontStyle.Italic else null,
                    fontFamily = if (run.code) FontFamily.Monospace else null,
                    background = if (run.code) colors.surfaceContainerHighest else androidx.compose.ui.graphics.Color.Unspecified,
                ), start, length)
                WebContentPolicy.validatedHttpUrl(run.link)?.let { url ->
                    addLink(LinkAnnotation.Url(url, TextLinkStyles(SpanStyle(color = colors.primary,
                        textDecoration = TextDecoration.Underline))) { links.open(url) }, start, length)
                }
            }
        }
    }
    val size = when (block.heading) {
        1 -> 24
        2 -> 21
        3 -> 19
        else -> if (block.pre) 14 else 16
    }
    var modifier = Modifier.fillMaxWidth().padding(start = (block.depth.coerceIn(1, 6) - 1).times(14).dp, top = 6.dp, bottom = 6.dp)
    if (block.quote) modifier = modifier.drawBehind {
        drawLine(colors.primary, Offset.Zero, Offset(0f, this.size.height), strokeWidth = 4.dp.toPx())
    }.padding(start = 12.dp)
    if (block.pre) modifier = modifier.background(colors.surfaceContainerHighest, RoundedCornerShape(8.dp)).padding(12.dp)
    Text(text, modifier, fontSize = size.sp, lineHeight = (size + 8).sp,
        fontWeight = if (block.heading > 0) FontWeight.Bold else FontWeight.Normal,
        color = if (block.quote) colors.onSurfaceVariant else colors.onSurface)
}
