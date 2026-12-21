package eu.kanade.tachiyomi.ui.reader.translate

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

class FireonTranslateActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val path = intent.getStringExtra("page_path") ?: ""
        if (path.isBlank()) android.widget.Toast.makeText(this, "Tradutor: página não recebida", android.widget.Toast.LENGTH_LONG).show()
        setContent {
            MaterialTheme {
                var status by remember { mutableStateOf("Lendo os balões da página...") }
                var progress by remember { mutableStateOf(0.15f) }
                var bitmap by remember { mutableStateOf<Bitmap?>(null) }
                var error by remember { mutableStateOf<String?>(null) }
                var showOriginal by remember { mutableStateOf(false) }
                var original by remember { mutableStateOf<Bitmap?>(null) }

                LaunchedEffect(path) {
                    try {
                        val result = withContext(Dispatchers.IO) {
                            val inspect = FireonTranslatorPrefs.inspect(this@FireonTranslateActivity)
                            val cache = fireonCacheFile(
                                this@FireonTranslateActivity,
                                path + if (inspect) "#inspect1" else "",
                            )
                            val src = BitmapFactory.decodeFile(path)
                                ?: throw IllegalStateException("Não consegui abrir a imagem da página")
                            original = src
                            if (cache.exists()) {
                                BitmapFactory.decodeFile(cache.absolutePath) ?: src
                            } else {
                                val blocks = fireonOcr(src)
                                if (blocks.isEmpty()) throw IllegalStateException("Nenhum texto encontrado nesta página")
                                withContext(Dispatchers.Main) {
                                    status = "Traduzindo ${blocks.size} balões com IA..."
                                    progress = 0.55f
                                }
                                val translations = fireonTranslateTexts(
                                    this@FireonTranslateActivity,
                                    blocks.map { it.text },
                                )
                                withContext(Dispatchers.Main) {
                                    status = "Desenhando o português nos balões..."
                                    progress = 0.85f
                                }
                                val translated = fireonDrawTranslations(src, blocks, translations)
                                val drawn = if (inspect) {
                                    fireonDrawInspection(src, translated, blocks, translations)
                                } else {
                                    translated
                                }
                                FileOutputStream(cache).use {
                                    drawn.compress(Bitmap.CompressFormat.PNG, 100, it)
                                }
                                drawn
                            }
                        }
                        bitmap = result
                        status = ""
                    } catch (e: Throwable) {
                        error = "Erro ao traduzir: " + (e.message ?: e.toString())
                        status = ""
                    }
                }

                Column(
                    modifier = Modifier.fillMaxSize().background(Color.Black),
                ) {
                    Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        val shown = if (showOriginal) original else bitmap
                        if (shown != null) {
                            var scale by remember { mutableStateOf(1f) }
                            var offsetX by remember { mutableStateOf(0f) }
                            var offsetY by remember { mutableStateOf(0f) }
                            val state = rememberTransformableState { zoom, pan, _ ->
                                scale = (scale * zoom).coerceIn(1f, 5f)
                                offsetX += pan.x; offsetY += pan.y
                            }
                            Image(
                                bitmap = shown.asImageBitmap(),
                                contentDescription = "Página traduzida",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize()
                                    .graphicsLayer(
                                        scaleX = scale, scaleY = scale,
                                        translationX = offsetX, translationY = offsetY,
                                    )
                                    .transformable(state),
                            )
                        } else if (error == null) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                androidx.compose.material3.LinearProgressIndicator(
                                    progress = { progress },
                                    color = Color(0xFFFF6A00),
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 48.dp),
                                )
                                Text(status, color = Color.White, modifier = Modifier.padding(16.dp))
                            }
                        } else {
                            Text(
                                error ?: "Erro",
                                color = Color.White,
                                modifier = Modifier.padding(24.dp),
                            )
                        }
                    }
                    Button(
                        onClick = { showOriginal = !showOriginal },
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                    ) {
                        Text(if (showOriginal) "Ver traduzida" else "Ver original")
                    }
                }
            }
        }
    }
}
