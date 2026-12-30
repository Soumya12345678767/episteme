/*
 * Episteme Reader - A native Android document reader.
 * Copyright (C) 2026 Episteme
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 * mail: epistemereader@gmail.com
 */
package com.aryan.reader.pdf

import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aryan.reader.MarkdownParser
import com.aryan.reader.R
import com.aryan.reader.areReaderAiFeaturesEnabled
import com.aryan.reader.callByokTextAi
import com.aryan.reader.shared.PDF_PAGE_CHAT_SYSTEM_INSTRUCTION
import com.aryan.reader.shared.ReaderAiFeature as AiFeature
import com.aryan.reader.shared.buildPdfPageChatPrompt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/** Gemini-style sparkle gradient: blue → violet → rose. */
private val SPARKLE_BLUE = Color(0xFF4285F4)
private val SPARKLE_VIOLET = Color(0xFF9B72CB)
private val SPARKLE_ROSE = Color(0xFFD96570)

/**
 * One message in the page chat. [streaming] marks the assistant bubble that is
 * still receiving chunks, so the UI can show a caret and keep the input busy.
 */
private data class PdfPageChatMessage(
    val id: Long,
    val fromUser: Boolean,
    val text: String,
    val isError: Boolean = false,
    val streaming: Boolean = false,
)

/**
 * State for one page-scoped chat. Held by [PdfPageAiChatOverlay] so dismissing
 * and reopening the sheet keeps the conversation for the same page; a page
 * change clears everything and re-reads that page.
 */
private class PdfPageChatState {
    val messages = mutableStateListOf<PdfPageChatMessage>()
    var pageText by mutableStateOf<String?>(null)
    var pageIndex by mutableIntStateOf(-1)
    var reading by mutableStateOf(false)
    var streaming by mutableStateOf(false)
    var requestJob: Job? = null
    private var nextId = 1L
    fun newId(): Long = nextId++
}

/**
 * Compact floating "ask this page" button for the PDF reader.
 *
 * Renders the Gemini-style double sparkle and only becomes active when tapped —
 * nothing is read from the document until the chat sheet opens, and the page's
 * text never leaves the device except in the user's own provider request.
 */
@Composable
fun PdfPageAiChatOverlay(
    context: Context,
    pageIndex: Int,
    pageNumber: Int,
    document: ReaderDocument?,
    bottomBarVisible: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!areReaderAiFeaturesEnabled(context)) return
    val scope = rememberCoroutineScope()
    val state = remember { PdfPageChatState() }
    var sheetOpen by remember { mutableStateOf(false) }
    val fabDesc = stringResource(R.string.pdf_ai_chat_fab_desc)

    // A page turn invalidates everything the chat knew.
    LaunchedEffect(pageIndex, document) {
        state.requestJob?.cancel()
        state.streaming = false
        state.reading = false
        state.messages.clear()
        state.pageText = null
        state.pageIndex = -1
    }

    // Only when the sheet is open does the current page get read.
    LaunchedEffect(sheetOpen, pageIndex, document) {
        if (!sheetOpen || document == null) return@LaunchedEffect
        if (state.pageIndex == pageIndex && state.pageText != null) return@LaunchedEffect
        state.reading = true
        state.pageText = null
        val text = readPdfPageText(document, pageIndex)
        state.pageIndex = pageIndex
        state.pageText = text
        state.reading = false
    }

    fun send(question: String) {
        val trimmed = question.trim()
        val text = state.pageText
        if (trimmed.isEmpty() || state.streaming || state.reading) return
        if (text.isNullOrBlank()) return
        val history = state.messages
            .filter { !it.isError }
            .chunked(2)
            .mapNotNull { pair ->
                val user = pair.getOrNull(0)?.takeIf { it.fromUser }?.text ?: return@mapNotNull null
                val assistant = pair.getOrNull(1)?.takeIf { !it.fromUser }?.text ?: return@mapNotNull null
                user to assistant
            }
            .takeLast(4)
        state.messages.add(PdfPageChatMessage(state.newId(), fromUser = true, text = trimmed))
        val answerId = state.newId()
        state.messages.add(PdfPageChatMessage(answerId, fromUser = false, text = "", streaming = true))
        state.streaming = true

        fun updateAnswer(block: (PdfPageChatMessage) -> PdfPageChatMessage) {
            val i = state.messages.indexOfFirst { it.id == answerId }
            if (i >= 0) state.messages[i] = block(state.messages[i])
        }

        state.requestJob = scope.launch {
            var full = StringBuilder()
            var received = false
            try {
                callByokTextAi(
                    context = context,
                    feature = AiFeature.CHAT,
                    systemInstruction = PDF_PAGE_CHAT_SYSTEM_INSTRUCTION,
                    userPrompt = buildPdfPageChatPrompt(
                        pageNumber = pageNumber,
                        pageText = text,
                        question = trimmed,
                        history = history,
                    ),
                    temperature = 0.3,
                    maxTokens = 2048,
                    onUpdate = { chunk ->
                        received = true
                        full.append(chunk)
                        updateAnswer { it.copy(text = full.toString(), streaming = true) }
                    },
                    onError = { error ->
                        if (full.isEmpty()) {
                            updateAnswer {
                                it.copy(
                                    text = context.getString(R.string.pdf_ai_chat_error, error),
                                    isError = true,
                                    streaming = false,
                                )
                            }
                        }
                    },
                )
                if (!received && full.isEmpty()) {
                    updateAnswer {
                        if (it.isError) it else it.copy(
                            text = context.getString(R.string.pdf_ai_chat_error, stringResourceSafe(context, R.string.ai_error_provider_empty_response)),
                            isError = true,
                            streaming = false,
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "AI chat request failed")
                updateAnswer {
                    it.copy(
                        text = context.getString(R.string.pdf_ai_chat_error, e.localizedMessage ?: ""),
                        isError = true,
                        streaming = false,
                    )
                }
            } finally {
                state.streaming = false
                updateAnswer { it.copy(streaming = false) }
            }
        }
    }

    GeminiSparkFab(
        contentDescription = fabDesc,
        modifier = modifier
            .navigationBarsPadding()
            .padding(
                end = 14.dp,
                bottom = if (bottomBarVisible) 92.dp else 24.dp,
            ),
        onClick = { sheetOpen = true },
    )

    if (sheetOpen) {
        PdfPageChatSheet(
            state = state,
            pageNumber = pageNumber,
            onSend = { send(it) },
            onStop = {
                state.requestJob?.cancel()
                state.requestJob = null
                state.streaming = false
                for (i in state.messages.indices) {
                    val m = state.messages[i]
                    if (m.streaming) state.messages[i] = m.copy(streaming = false)
                }
            },
            onDismiss = {
                state.requestJob?.cancel()
                state.requestJob = null
                state.streaming = false
                sheetOpen = false
            },
        )
    }
}

private fun stringResourceSafe(context: Context, id: Int): String =
    runCatching { context.getString(id) }.getOrDefault("")

/**
 * The floating button: a small white disc with the double Gemini-style sparkle.
 * The gradient sweeps and the stars breathe slowly; the motion pauses while the
 * user is not looking at the reader (no continuous work while idle in a sheet).
 */
@Composable
private fun GeminiSparkFab(
    contentDescription: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier
            .size(44.dp)
            .semantics { this.contentDescription = contentDescription }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClick,
            ),
        shape = CircleShape,
        color = colors.surfaceContainerHighest.copy(alpha = 0.96f),
        contentColor = colors.onSurface,
        tonalElevation = 3.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Box(contentAlignment = Alignment.Center) {
            GeminiSparkle(size = 24.dp, active = false)
        }
    }
}

/**
 * Two 4-pointed stars in the Gemini gradient. [active] speeds up the sweep and
 * pulses the stars (used while an answer is streaming, i.e. "thinking").
 */
@Composable
fun GeminiSparkle(
    size: Dp,
    modifier: Modifier = Modifier,
    active: Boolean = false,
) {
    val transition = rememberInfiniteTransition(label = "geminiSparkle")
    val sweep by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (active) 1600 else 4200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sparkleSweep",
    )
    val pulse by transition.animateFloat(
        initialValue = 0.9f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (active) 700 else 1500, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "sparklePulse",
    )
    val twinkle by transition.animateFloat(
        initialValue = 0.45f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (active) 600 else 1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "sparkleTwinkle",
    )

    Canvas(modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val bigR = minOf(w, h) * 0.36f * pulse
        val bigCenter = Offset(w * 0.42f, h * 0.58f)
        val smallR = bigR * 0.44f
        val smallCenter = Offset(w * 0.79f, h * 0.22f)

        // A moving diagonal gradient keeps the spectrum alive without a redraw
        // loop beyond the single float that drives it.
        val brush = Brush.linearGradient(
            colors = listOf(SPARKLE_BLUE, SPARKLE_VIOLET, SPARKLE_ROSE),
            start = Offset(
                x = w * (1.6f * sweep - 1.2f),
                y = 0f,
            ),
            end = Offset(
                x = w * (1.6f * sweep + 0.6f),
                y = h,
            ),
        )

        fun sparklePath(center: Offset, radius: Float): Path = Path().apply {
            val c = center
            val k = radius * 0.14f
            moveTo(c.x, c.y - radius)
            cubicTo(c.x + k, c.y - radius * 0.42f, c.x + radius * 0.42f, c.y - k, c.x + radius, c.y)
            cubicTo(c.x + radius * 0.42f, c.y + k, c.x + k, c.y + radius * 0.42f, c.x, c.y + radius)
            cubicTo(c.x - k, c.y + radius * 0.42f, c.x - radius * 0.42f, c.y + k, c.x - radius, c.y)
            cubicTo(c.x - radius * 0.42f, c.y - k, c.x - k, c.y - radius * 0.42f, c.x, c.y - radius)
            close()
        }

        drawPath(sparklePath(bigCenter, bigR), brush = brush)
        translate(left = 0f, top = 0f) {
            drawPath(
                path = sparklePath(smallCenter, smallR),
                brush = brush,
                alpha = twinkle,
            )
        }
    }
}

/**
 * The compact chat sheet. Shows only the conversation and the input; the page
 * itself is summarised in the subtitle so the scope of what the AI saw is
 * always visible.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun PdfPageChatSheet(
    state: PdfPageChatState,
    pageNumber: Int,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val listState = rememberLazyListState()
    var input by remember { mutableStateOf("") }
    val colors = MaterialTheme.colorScheme
    val canSend = input.isNotBlank() && !state.streaming && !state.reading && !state.pageText.isNullOrBlank()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 320.dp, max = 560.dp)
                .imePadding()
                .navigationBarsPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GeminiSparkle(size = 20.dp, active = state.streaming)
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.pdf_ai_chat_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(R.string.pdf_ai_chat_subtitle, pageNumber),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (state.streaming) {
                    IconButton(onClick = onStop) {
                        Icon(Icons.Default.Stop, contentDescription = stringResource(R.string.pdf_ai_chat_stop))
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.pdf_ai_chat_close))
                }
            }

            Spacer(Modifier.width(1.dp))

            when {
                state.reading -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = stringResource(R.string.pdf_ai_chat_reading),
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }

                state.messages.isEmpty() -> {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = if (state.pageText.isNullOrBlank()) {
                                stringResource(R.string.pdf_ai_chat_no_text)
                            } else {
                                stringResource(R.string.pdf_ai_chat_empty_body)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                        if (!state.pageText.isNullOrBlank()) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(
                                    R.string.pdf_ai_chat_suggest_summary,
                                    R.string.pdf_ai_chat_suggest_key_points,
                                    R.string.pdf_ai_chat_suggest_explain,
                                ).forEach { res ->
                                    val label = stringResource(res)
                                    SuggestionChip(
                                        onClick = { onSend(label) },
                                        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                                        shape = RoundedCornerShape(12.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                else -> {
                    LaunchedEffect(state.messages.size, state.messages.lastOrNull()?.text) {
                        if (state.messages.isNotEmpty()) {
                            listState.animateScrollToItem(state.messages.lastIndex)
                        }
                    }
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(state.messages, key = { it.id }) { message ->
                            if (message.fromUser) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 16.dp, bottomEnd = 4.dp),
                                        color = colors.primaryContainer.copy(alpha = 0.75f),
                                        contentColor = colors.onPrimaryContainer,
                                    ) {
                                        Text(
                                            text = message.text,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        )
                                    }
                                }
                            } else {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    if (message.isError) {
                                        Text(
                                            text = message.text,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.error,
                                        )
                                    } else {
                                        val rendered = remember(message.text) { MarkdownParser.parse(message.text) }
                                        Text(
                                            text = if (message.streaming) {
                                                androidx.compose.ui.text.AnnotatedString(rendered.text + "\u258D")
                                            } else {
                                                rendered
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = colors.onSurface,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = {
                        Text(
                            text = stringResource(R.string.pdf_ai_chat_hint),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    textStyle = MaterialTheme.typography.bodyMedium,
                    shape = RoundedCornerShape(24.dp),
                    maxLines = 4,
                    enabled = !state.reading && !state.pageText.isNullOrBlank(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (canSend) {
                                onSend(input)
                                input = ""
                            }
                        },
                    ),
                )
                Spacer(Modifier.width(8.dp))
                FilledIconButton(
                    onClick = {
                        if (canSend) {
                            onSend(input)
                            input = ""
                        }
                    },
                    enabled = canSend,
                    shape = CircleShape,
                    modifier = Modifier.padding(bottom = 4.dp),
                ) {
                    if (state.streaming) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = colors.onPrimary,
                        )
                    } else {
                        Icon(
                            Icons.Default.ArrowUpward,
                            contentDescription = stringResource(R.string.pdf_ai_chat_send),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Reads the text of exactly one PDF page, with Pdfium on the IO dispatcher.
 * Returns an empty string when the page has no text layer (a scanned page).
 */
private suspend fun readPdfPageText(document: ReaderDocument, pageIndex: Int): String =
    withContext(Dispatchers.IO) {
        var page: ReaderPage? = null
        var textPage: ReaderTextPage? = null
        try {
            PdfiumEngineProvider.awaitBackgroundPdfiumTurn()
            page = document.openPage(pageIndex)
            textPage = page?.openTextPage()
            val count = textPage?.textPageCountChars() ?: 0
            if (count > 0) {
                textPage?.textPageGetText(0, count)?.trim().orEmpty()
            } else {
                ""
            }
        } catch (e: Exception) {
            Timber.e(e, "AI chat: could not read page $pageIndex")
            ""
        } finally {
            runCatching { textPage?.close() }
            runCatching { page?.close() }
        }
    }
