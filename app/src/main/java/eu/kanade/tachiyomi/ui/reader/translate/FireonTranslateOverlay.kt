package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

sealed interface FireonOverlayState {
    data class Loading(val stage: String) : FireonOverlayState
    data class Done(
        val original: Bitmap,
        val translated: Bitmap,
        val showOriginal: Boolean = false,
    ) : FireonOverlayState
    data class Error(val message: String) : FireonOverlayState
}

/**
 * Translation shown directly over the reader page: no new screen, no big
 * button. Tap toggles original/translated, pinch zooms, small ✕ (or back)
 * returns to the reader exactly where it was.
 */
@Composable
fun FireonTranslateOverlay(
    state: FireonOverlayState,
    onToggle: () -> Unit,
    onClose: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            is FireonOverlayState.Loading -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color(0xFFFF6A00))
                Text(
                    state.stage,
                    color = Color.White,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
            is FireonOverlayState.Error -> Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(32.dp),
            ) {
                val parts = state.message.split("\n\nDetalhe técnico:", limit = 2)
                Text(
                    parts[0],
                    color = Color.White,
                    fontSize = 17.sp,
                    textAlign = TextAlign.Center,
                )
                if (parts.size > 1) {
                    Text(
                        "Detalhe técnico:" + parts[1],
                        color = Color.White.copy(alpha = 0.55f),
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 14.dp),
                    )
                }
            }
            is FireonOverlayState.Done -> {
                var scale by remember { mutableStateOf(1f) }
                var offsetX by remember { mutableStateOf(0f) }
                var offsetY by remember { mutableStateOf(0f) }
                val transformState = rememberTransformableState { zoom, pan, _ ->
                    scale = (scale * zoom).coerceIn(1f, 5f)
                    offsetX += pan.x
                    offsetY += pan.y
                }
                val shownRaw = if (state.showOriginal) state.original else state.translated
                val shown = remember(shownRaw) {
                    val maxDim = 2048
                    val ratio = minOf(1f, maxDim.toFloat() / maxOf(shownRaw.width, shownRaw.height))
                    if (ratio < 1f) {
                        android.graphics.Bitmap.createScaledBitmap(
                            shownRaw,
                            (shownRaw.width * ratio).toInt().coerceAtLeast(1),
                            (shownRaw.height * ratio).toInt().coerceAtLeast(1),
                            true,
                        )
                    } else {
                        shownRaw
                    }
                }
                Image(
                    bitmap = shown.asImageBitmap(),
                    contentDescription = "Página traduzida",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = scale, scaleY = scale,
                            translationX = offsetX, translationY = offsetY,
                        )
                        .transformable(transformState)
                        .pointerInput(Unit) {
                            detectTapGestures(
                            onTap = { onToggle() },
                            onDoubleTap = {
                                if (scale > 1.05f) {
                                    scale = 1f; offsetX = 0f; offsetY = 0f
                                } else {
                                    scale = 2.5f
                                }
                            },
                        )
                        },
                )
                Text(
                    if (state.showOriginal) "original" else "traduzida",
                    color = Color.White.copy(alpha = 0.75f),
                    fontSize = 12.sp,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 20.dp)
                        .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(14.dp)
                .size(38.dp)
                .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                .clickable { onClose() },
            contentAlignment = Alignment.Center,
        ) {
            Text("✕", color = Color.White, fontSize = 17.sp)
        }
    }
}
