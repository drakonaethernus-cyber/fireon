package eu.kanade.tachiyomi.ui.reader.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

object FireonTranslatorPrefs {
    const val PREFS = "fireon_translator"
    const val DEFAULT_BASE = "https://generativelanguage.googleapis.com/v1beta/openai"
    const val DEFAULT_MODEL = "gemini-3.8-flash"
    fun apiKey(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("api_key", "") ?: ""
    fun baseUrl(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("base_url", DEFAULT_BASE) ?: DEFAULT_BASE
    fun model(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
    fun save(c: Context, key: String, base: String, model: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("api_key", key.trim()).putString("base_url", base.trim())
            .putString("model", model.trim()).apply()
    }
}

data class FireonBlock(val text: String, val box: Rect)

suspend fun fireonOcr(bitmap: Bitmap): List<FireonBlock> = suspendCancellableCoroutine { cont ->
    val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    recognizer.process(InputImage.fromBitmap(bitmap, 0))
        .addOnSuccessListener { result ->
            val blocks = result.textBlocks.mapNotNull { b ->
                val box = b.boundingBox ?: return@mapNotNull null
                val text = b.text.replace("\n", " ").trim()
                if (text.length < 2) null else FireonBlock(text, box)
            }
            if (cont.isActive) cont.resume(blocks)
        }
        .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
}

fun fireonTranslateTexts(context: Context, texts: List<String>): List<String> {
    val key = FireonTranslatorPrefs.apiKey(context)
    require(key.isNotBlank()) { "Configure a chave de API em Configurações > AI translator" }
    val base = FireonTranslatorPrefs.baseUrl(context).trimEnd('/')
    val model = FireonTranslatorPrefs.model(context)
    val numbered = texts.mapIndexed { i, t -> "${i + 1}. $t" }.joinToString("\n")
    val prompt = "Traduza cada fala numerada de quadrinhos para português brasileiro natural, " +
        "curto o bastante para caber no balão. Responda SOMENTE com as falas traduzidas, " +
        "uma por linha, mantendo a numeração, sem explicações.\n\n$numbered"
    val body = JSONObject()
        .put("model", model)
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
        .toString()
    val conn = URL("$base/chat/completions").openConnection() as HttpURLConnection
    conn.requestMethod = "POST"
    conn.connectTimeout = 30000
    conn.readTimeout = 90000
    conn.setRequestProperty("Content-Type", "application/json")
    conn.setRequestProperty("Authorization", "Bearer $key")
    conn.doOutput = true
    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
    val code = conn.responseCode
    val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)
        ?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
    if (code !in 200..299) throw IllegalStateException("API retornou $code: ${resp.take(300)}")
    val content = JSONObject(resp).getJSONArray("choices").getJSONObject(0)
        .getJSONObject("message").getString("content")
    val lines = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val result = MutableList(texts.size) { texts[it] }
    for (line in lines) {
        val m = Regex("^(\\d+)[.)\\-:]\\s*(.*)$").find(line) ?: continue
        val idx = m.groupValues[1].toIntOrNull()?.minus(1) ?: continue
        if (idx in result.indices && m.groupValues[2].isNotBlank()) result[idx] = m.groupValues[2]
    }
    return result
}

fun fireonDrawTranslations(source: Bitmap, blocks: List<FireonBlock>, translations: List<String>): Bitmap {
    val out = source.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = Canvas(out)
    val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    blocks.forEachIndexed { i, block ->
        val text = translations.getOrNull(i)?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
        val pad = maxOf(6f, block.box.width() * 0.04f)
        val rect = RectF(
            block.box.left - pad, block.box.top - pad,
            block.box.right + pad, block.box.bottom + pad,
        )
        canvas.drawRoundRect(rect, pad * 1.5f, pad * 1.5f, bg)
        var size = (block.box.height() / 2.2f).coerceIn(14f, 64f)
        var lines: List<String>
        while (true) {
            tp.textSize = size
            lines = wrapText(text, tp, rect.width() - pad * 2)
            val needed = lines.size * size * 1.15f
            if (needed <= rect.height() - pad || size <= 12f) break
            size -= 2f
        }
        val lineH = size * 1.15f
        var y = rect.centerY() - (lines.size - 1) * lineH / 2 + size * 0.35f
        for (line in lines) {
            canvas.drawText(line, rect.centerX(), y, tp)
            y += lineH
        }
    }
    return out
}

private fun wrapText(text: String, paint: Paint, maxWidth: Float): List<String> {
    val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val lines = mutableListOf<String>()
    var current = ""
    for (w in words) {
        val trial = if (current.isEmpty()) w else "$current $w"
        if (paint.measureText(trial) <= maxWidth || current.isEmpty()) {
            current = trial
        } else {
            lines.add(current); current = w
        }
    }
    if (current.isNotEmpty()) lines.add(current)
    return lines.ifEmpty { listOf(text) }
}

fun fireonCacheFile(context: Context, sourcePath: String): File {
    val dir = File(context.cacheDir, "fireon_translated").apply { mkdirs() }
    val hash = sourcePath.hashCode().toString(16) + "_" + File(sourcePath).length()
    return File(dir, "translated_$hash.png")
}
