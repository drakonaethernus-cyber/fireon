package eu.kanade.tachiyomi.ui.reader.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.LruCache
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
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
    fun offline(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("offline", false)
    fun saveOffline(c: Context, offline: Boolean) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("offline", offline).apply()
    }
    fun save(c: Context, key: String, base: String, model: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("api_key", key.trim()).putString("base_url", base.trim())
            .putString("model", model.trim()).apply()
    }
}

/** box = bounds of the original text itself (not the whole balloon). */
data class FireonBlock(val text: String, val box: Rect, val lineHeight: Float)

private val fireonMemoryCache = LruCache<String, Bitmap>(6)

/** OCR blocks per page path, shared by the loading page and the translation. */
private val fireonBlockCache = LruCache<String, List<FireonBlock>>(8)

fun fireonCacheFile(context: Context, sourcePath: String): File {
    val dir = File(context.cacheDir, "fireon_translated").apply { mkdirs() }
    val hash = sourcePath.hashCode().toString(16) + "_" + File(sourcePath).length()
    return File(dir, "translated_$hash.jpg")
}

/**
 * The one translated-page cache file, used by every caller. The shape
 * suffix invalidates pages cached by older balloon-shape detection.
 */
fun fireonTranslatedCacheFile(context: Context, path: String): File =
    fireonCacheFile(
        context,
        path + (if (FireonTranslatorPrefs.offline(context)) "#offline" else "#online") + "#shape6",
    )

fun fireonLoadingCacheFile(context: Context, path: String): File =
    fireonCacheFile(context, path + "#loading#shape6")

/**
 * Loading version of a page: same art, every balloon covered in its own
 * shape (round or square, from the closed black border) with loading dots
 * where the speech will go. Shown while translation runs, then replaced by
 * the translated page. Returns null when no balloon text was found.
 */
suspend fun fireonLoadingPage(context: Context, path: String): File? =
    withContext(Dispatchers.IO) {
        val cache = fireonLoadingCacheFile(context, path)
        if (cache.exists() && cache.length() > 0L) return@withContext cache
        val src = BitmapFactory.decodeFile(path) ?: return@withContext null
        val blocks = fireonBlockCache.get(path) ?: fireonOcr(src).also {
            fireonBlockCache.put(path, it)
        }
        if (blocks.isEmpty()) return@withContext null
        val drawn = fireonDrawTranslations(src, blocks, blocks.map { "•••" })
        runCatching {
            FileOutputStream(cache).use { drawn.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        }
        cache.takeIf { it.exists() && it.length() > 0L }
    }

/**
 * Full fast pipeline for one page. Returns original to translated.
 * Cache: memory, then JPEG on disk; OCR on a downscaled copy; ONE API call
 * with every balloon together.
 */
suspend fun fireonTranslatePage(
    context: Context,
    path: String,
    onStage: (String) -> Unit = {},
): Pair<Bitmap, Bitmap> = withContext(Dispatchers.IO) {
    val cache = fireonTranslatedCacheFile(context, path)
    val key = cache.absolutePath
    val src = BitmapFactory.decodeFile(path)
        ?: throw IllegalStateException("Não consegui abrir a imagem da página")
    fireonMemoryCache.get(key)?.let { return@withContext src to it }
    if (cache.exists()) {
        BitmapFactory.decodeFile(cache.absolutePath)?.let {
            fireonMemoryCache.put(key, it)
            return@withContext src to it
        }
    }
    onStage("Lendo os balões...")
    val blocks = fireonBlockCache.get(path) ?: fireonOcr(src).also {
        fireonBlockCache.put(path, it)
    }
    if (blocks.isEmpty()) throw IllegalStateException("Nenhum texto encontrado nesta página")
    onStage("Traduzindo ${blocks.size} balões...")
    val translations = if (FireonTranslatorPrefs.offline(context)) {
        onStage("Traduzindo no aparelho...")
        fireonTranslateOffline(blocks.map { it.text })
    } else {
        fireonTranslateTexts(context, blocks.map { it.text })
    }
    onStage("Desenhando nos balões...")
    val drawn = fireonDrawTranslations(src, blocks, translations)
    runCatching {
        FileOutputStream(cache).use { drawn.compress(Bitmap.CompressFormat.JPEG, 88, it) }
    }
    fireonMemoryCache.put(key, drawn)
    src to drawn
}

suspend fun fireonOcr(bitmap: Bitmap): List<FireonBlock> {
    // OCR is much faster on a smaller copy; balloon text stays readable.
    val maxDim = 1500
    val scale = minOf(1f, maxDim.toFloat() / maxOf(bitmap.width, bitmap.height))
    val ocrBitmap = if (scale < 1f) {
        Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    } else {
        bitmap
    }
    val raw = suspendCancellableCoroutine { cont ->
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        recognizer.process(InputImage.fromBitmap(ocrBitmap, 0))
            .addOnSuccessListener { result ->
                val blocks = result.textBlocks.mapNotNull { b ->
                    val box = b.boundingBox ?: return@mapNotNull null
                    val text = b.text.replace("\n", " ").trim()
                    if (text.length < 2) return@mapNotNull null
                    val lines = b.lines.size.coerceAtLeast(1)
                    FireonBlock(text, box, box.height().toFloat() / lines)
                }
                if (cont.isActive) cont.resume(blocks)
            }
            .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
    }
    val inv = 1f / scale
    val scaled = if (scale < 1f) {
        raw.map { b ->
            FireonBlock(
                b.text,
                Rect(
                    (b.box.left * inv).toInt(), (b.box.top * inv).toInt(),
                    (b.box.right * inv).toInt(), (b.box.bottom * inv).toInt(),
                ),
                b.lineHeight * inv,
            )
        }
    } else {
        raw
    }
    return fireonGroupBlocks(scaled)
}

/**
 * Merge only blocks that clearly belong to the same balloon: strong horizontal
 * overlap and a small vertical gap. Loose merging was creating giant boxes
 * covering whole panels.
 */
fun fireonGroupBlocks(raw: List<FireonBlock>): List<FireonBlock> {
    if (raw.size < 2) return raw
    val sorted = raw.sortedWith(compareBy({ it.box.top }, { it.box.left }))
    val groups = mutableListOf<MutableList<FireonBlock>>()
    for (block in sorted) {
        val target = groups.firstOrNull { group ->
            val union = group.fold(Rect(group[0].box)) { acc, b -> acc.union(b.box); acc }
            val gapY = maxOf(block.box.top - union.bottom, union.top - block.box.bottom)
            val overlapX = minOf(block.box.right, union.right) - maxOf(block.box.left, union.left)
            val minWidth = minOf(block.box.width(), union.width()).coerceAtLeast(1)
            gapY <= block.lineHeight * 0.7f && overlapX > minWidth * 0.4f
        }
        if (target != null) target.add(block) else groups.add(mutableListOf(block))
    }
    return groups.map { group ->
        val union = group.fold(Rect(group[0].box)) { acc, b -> acc.union(b.box); acc }
        FireonBlock(
            group.joinToString(" ") { it.text },
            union,
            group.map { it.lineHeight }.average().toFloat(),
        )
    }
}

class FireonApiException(val code: Int, val detail: String) :
    IllegalStateException(fireonFriendlyError(code, detail))

fun fireonFriendlyError(code: Int, detail: String): String {
    val friendly = when (code) {
        503 -> "O modelo de tradução está sobrecarregado agora. Tente de novo em alguns segundos."
        429 -> "Limite de traduções atingido por enquanto. Espere um pouco e tente de novo."
        401, 403 -> "A chave de API foi recusada. Confira a chave em Configurações > AI translator."
        404 -> "O modelo configurado não foi encontrado. Confira o modelo em Configurações > AI translator."
        in 500..599 -> "O serviço de tradução falhou agora. Tente de novo em alguns segundos."
        else -> "Não consegui traduzir agora. Tente de novo."
    }
    val clean = detail.replace(Regex("\\s+"), " ").trim().take(160)
    return friendly + "\n\nDetalhe técnico: HTTP $code" + if (clean.isNotEmpty()) " - $clean" else ""
}

private fun fireonChatCompletion(base: String, key: String, model: String, prompt: String): String {
    val body = JSONObject()
        .put("model", model)
        .put("temperature", 0)
        .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
        .toString()
    val conn = URL("$base/chat/completions").openConnection() as HttpURLConnection
    conn.requestMethod = "POST"
    conn.connectTimeout = 20000
    conn.readTimeout = 60000
    conn.setRequestProperty("Content-Type", "application/json")
    conn.setRequestProperty("Authorization", "Bearer $key")
    conn.doOutput = true
    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
    val code = conn.responseCode
    val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)
        ?.bufferedReader(Charsets.UTF_8)?.readText() ?: ""
    if (code !in 200..299) {
        // Extract just the human message from the error JSON, never dump raw JSON.
        val msg = runCatching {
            val root = JSONObject(resp.trim().removePrefix("[").removeSuffix("]"))
            root.getJSONObject("error").optString("message")
        }.getOrDefault("")
        throw FireonApiException(code, msg.ifBlank { resp.take(160) })
    }
    return JSONObject(resp).getJSONArray("choices").getJSONObject(0)
        .getJSONObject("message").getString("content")
}

/** Retry 503/429 with short backoff. Returns content or throws last error. */
private fun fireonChatWithRetry(base: String, key: String, model: String, prompt: String): String {
    var last: FireonApiException? = null
    for (attempt in 1..3) {
        try {
            return fireonChatCompletion(base, key, model, prompt)
        } catch (e: FireonApiException) {
            last = e
            if (e.code != 503 && e.code != 429) throw e
            if (attempt < 3) Thread.sleep(attempt * 1500L)
        }
    }
    throw last ?: IllegalStateException("Não consegui traduzir agora. Tente de novo.")
}

/**
 * Pick a lighter reserve model from the provider list, preferring flash-lite,
 * then any other flash. Falls back to a lite variant guess. Never changes
 * the saved configuration.
 */
private fun fireonReserveModel(base: String, key: String, configured: String): String? {
    val ids = runCatching {
        val conn = URL("$base/models").openConnection() as HttpURLConnection
        conn.connectTimeout = 10000
        conn.readTimeout = 15000
        conn.setRequestProperty("Authorization", "Bearer $key")
        if (conn.responseCode !in 200..299) return@runCatching emptyList<String>()
        val data = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).readText())
            .optJSONArray("data") ?: return@runCatching emptyList<String>()
        (0 until data.length()).mapNotNull {
            data.optJSONObject(it)?.optString("id")?.removePrefix("models/")?.takeIf { id -> id.isNotBlank() }
        }
    }.getOrDefault(emptyList())
    val others = ids.filter { it != configured }
    return others.firstOrNull { it.contains("flash-lite") }
        ?: others.firstOrNull { it.contains("flash") }
        ?: if (!configured.contains("lite")) "$configured-lite" else null
}


suspend fun fireonTranslateOffline(texts: List<String>): List<String> =
    suspendCancellableCoroutine { cont ->
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.PORTUGUESE)
            .build()
        val translator = Translation.getClient(options)
        translator.downloadModelIfNeeded()
            .addOnSuccessListener {
                val results = MutableList(texts.size) { texts[it] }
                var remaining = texts.size
                if (remaining == 0 && cont.isActive) cont.resume(results)
                texts.forEachIndexed { i, text ->
                    translator.translate(text)
                        .addOnSuccessListener { translated ->
                            results[i] = translated
                            if (--remaining == 0 && cont.isActive) cont.resume(results)
                        }
                        .addOnFailureListener {
                            if (--remaining == 0 && cont.isActive) cont.resume(results)
                        }
                }
            }
            .addOnFailureListener { e ->
                if (cont.isActive) {
                    cont.resumeWithException(
                        IllegalStateException(
                            "Não consegui baixar o modelo offline. Conecte na internet uma vez " +
                                "para baixar e depois funciona sem internet.\n\nDetalhe técnico: ${e.message}",
                        ),
                    )
                }
            }
    }

fun fireonTranslateTexts(context: Context, texts: List<String>): List<String> {
    val key = FireonTranslatorPrefs.apiKey(context)
    require(key.isNotBlank()) { "Configure a chave de API em Configurações > AI translator" }
    val base = FireonTranslatorPrefs.baseUrl(context).trimEnd('/')
    val model = FireonTranslatorPrefs.model(context)
    val numbered = texts.mapIndexed { i, t -> "${i + 1}. $t" }.joinToString("\n")
    val prompt = "Traduza cada fala numerada de HQ para português brasileiro natural e curto, " +
        "para caber no balão, mantendo tom e nomes. Se for letreiro de loja, placa, logo ou " +
        "efeito sonoro, responda só [IGNORAR]. Responda só as linhas numeradas, sem aspas.\n\n$numbered"
    val content = try {
        fireonChatWithRetry(base, key, model, prompt)
    } catch (e: FireonApiException) {
        if (e.code != 503 && e.code != 429) throw e
        // Configured model overloaded: one shot on a lighter reserve model.
        val reserve = fireonReserveModel(base, key, model) ?: throw e
        try {
            fireonChatWithRetry(base, key, reserve, prompt)
        } catch (reserveError: FireonApiException) {
            throw e
        }
    }
    val lines = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val result = MutableList(texts.size) { texts[it] }
    for (line in lines) {
        val m = Regex("^(\\d+)[.)\\-:]\\s*(.*)$").find(line) ?: continue
        val idx = m.groupValues[1].toIntOrNull()?.minus(1) ?: continue
        if (idx in result.indices && m.groupValues[2].isNotBlank()) result[idx] = m.groupValues[2]
    }
    return result
}


/** One detected balloon: bounds, shape and its own fill color. */
private data class FireonBalloon(
    val bounds: RectF, val oval: Boolean, val fill: Int,
    // Exact interior scanlines from the flood fill: for each row starting
    // at maskTop, the leftmost and rightmost interior pixel. Painting
    // these erases every original letter inside the balloon, respects
    // the bite where a neighbour balloon eats into this one, and never
    // grows beyond the black border circuit.
    val maskTop: Int = 0,
    val maskLeft: IntArray = IntArray(0),
    val maskRight: IntArray = IntArray(0),
)

fun fireonDrawTranslations(source: Bitmap, blocks: List<FireonBlock>, translations: List<String>): Bitmap {
    val out = source.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = Canvas(out)
    val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    // Detect every balloon first so overlaps between neighbours can be
    // resolved before anything is painted.
    data class Job(val block: FireonBlock, val text: String, var balloon: FireonBalloon)
    val jobs = mutableListOf<Job>()
    blocks.forEachIndexed { i, block ->
        val text = translations.getOrNull(i)?.trim().orEmpty()
        if (text.isBlank() || text.equals("[IGNORAR]", ignoreCase = true)) return@forEachIndexed
        if (text.equals(block.text, ignoreCase = true)) return@forEachIndexed
        jobs.add(Job(block, text, fireonFloodBalloon(source, block.box)))
    }
    // No shrinking: each cover paints only its own detected interior,
    // so balloons that overlap in the original drawing keep exactly
    // their visible portion, bite included, and never invade a
    // neighbour beyond what the artist drew.
    for (job in jobs) {
        val block = job.block
        val text = job.text
        val balloon = job.balloon.bounds
        val oval = job.balloon.oval
        val bgColor = job.balloon.fill
        val cx = balloon.centerX()
        val cy = balloon.centerY()
        val innerW = balloon.width() * if (oval) 0.76f else 0.92f
        val innerH = balloon.height() * if (oval) 0.80f else 0.92f

        var size = (block.lineHeight * 1.05f).coerceIn(12f, 90f)
        var lines: List<String>
        while (true) {
            tp.textSize = size
            lines = wrapText(text, tp, innerW)
            val neededH = lines.size * size * 1.12f
            val widest = lines.maxOfOrNull { tp.measureText(it) } ?: 0f
            if ((neededH <= innerH && widest <= innerW) || size <= 10f) break
            size -= 1.5f
        }
        while (size < block.lineHeight * 1.6f) {
            val trial = size + 2f
            tp.textSize = trial
            val trialLines = wrapText(text, tp, innerW)
            val widest = trialLines.maxOfOrNull { tp.measureText(it) } ?: 0f
            if (trialLines.size * trial * 1.12f > innerH || widest > innerW) break
            size = trial
            lines = trialLines
        }
        tp.textSize = size

        bg.color = bgColor
        val luminance = (0.299 * Color.red(bgColor) + 0.587 * Color.green(bgColor) +
            0.114 * Color.blue(bgColor)) / 255.0
        tp.color = if (luminance < 0.45) Color.WHITE else Color.BLACK
        // Paint exactly the detected interior: the original black border
        // stays visible around the cover, so the balloon keeps its own
        // outline, size and shape. No growth beyond the border.
        if (job.balloon.maskLeft.isNotEmpty()) {
            // Erase the whole interior scanline by scanline, letters
            // included, even where the Portuguese is shorter than the
            // original. Rows through the original text box are widened
            // to the full text width so no letter fragment survives at
            // the edges.
            for (row in job.balloon.maskLeft.indices) {
                var l = job.balloon.maskLeft[row]
                var r = job.balloon.maskRight[row]
                if (l > r) continue
                val y = job.balloon.maskTop + row
                if (y in block.box.top..block.box.bottom) {
                    l = minOf(l, block.box.left - 2)
                    r = maxOf(r, block.box.right + 2)
                }
                canvas.drawRect(l.toFloat(), y.toFloat(), r + 1f, y + 1f, bg)
            }
        } else if (oval) {
            canvas.drawOval(balloon, bg)
            // Fallback shape may not cover letter corners: erase the
            // original text box too.
            canvas.drawRect(
                block.box.left - 3f, block.box.top - 3f,
                block.box.right + 3f, block.box.bottom + 3f, bg,
            )
        } else {
            val radius = minOf(balloon.width(), balloon.height()) * 0.05f
            canvas.drawRoundRect(balloon, radius, radius, bg)
        }

        val lineH = size * 1.12f
        var y = cy - (lines.size - 1) * lineH / 2 + size * 0.35f
        for (line in lines) {
            canvas.drawText(line, cx, y, tp)
            y += lineH
        }
    }
    return out
}

/**
 * Find the balloon by flood fill, the way Julian described it: letters
 * inside, black border in a closed circuit around them, whatever the fill
 * color is. The fill starts around the text and cannot cross dark border
 * pixels, so the region is the balloon interior itself and can never spill
 * into the artwork. Hard caps relative to the text box stop any leak
 * through the tail opening from becoming a giant cover. Shape comes from
 * how much of its bounding box the region fills: an oval fills about
 * three quarters, a square box almost everything.
 */
private fun fireonFloodBalloon(source: Bitmap, box: Rect): FireonBalloon {
    val fallbackFill = fireonSampleBackground(source, box)
    fun fallback(): FireonBalloon {
        val padX = maxOf(8f, box.width() * 0.14f)
        val padY = maxOf(7f, box.height() * 0.20f)
        return FireonBalloon(
            RectF(box.left - padX, box.top - padY, box.right + padX, box.bottom + padY),
            oval = true,
            fill = fallbackFill,
        )
    }
    // Search window: generous around the text, but capped. A real balloon
    // is at most about twice the text width; anything beyond is artwork.
    val maxW = maxOf(box.width() * 2.0f, box.width() + 90f)
    val maxH = maxOf(box.height() * 2.3f, box.height() + 90f)
    val winL = maxOf(0, (box.centerX() - maxW / 2).toInt())
    val winT = maxOf(0, (box.centerY() - maxH / 2).toInt())
    val winR = minOf(source.width - 1, (box.centerX() + maxW / 2).toInt())
    val winB = minOf(source.height - 1, (box.centerY() + maxH / 2).toInt())
    val winW = winR - winL + 1
    val winH = winB - winT + 1
    if (winW < 8 || winH < 8) return fallback()

    // Seed color: median of non-dark pixels inside the text box, i.e. the
    // balloon fill right around the letters.
    val seedSamples = mutableListOf<Int>()
    var sy = box.top
    while (sy <= box.bottom) {
        var sx = box.left
        while (sx <= box.right) {
            if (sx in 0 until source.width && sy in 0 until source.height) {
                val c = source.getPixel(sx, sy)
                val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                if (lum > 110) seedSamples.add(c)
            }
            sx += 3
        }
        sy += 3
    }
    if (seedSamples.size < 8) return fallback()
    val seedR = seedSamples.map { Color.red(it) }.sorted()[seedSamples.size / 2]
    val seedG = seedSamples.map { Color.green(it) }.sorted()[seedSamples.size / 2]
    val seedB = seedSamples.map { Color.blue(it) }.sorted()[seedSamples.size / 2]

    val pixels = IntArray(winW * winH)
    source.getPixels(pixels, 0, winW, winL, winT, winW, winH)
    fun passable(x: Int, y: Int): Boolean {
        val c = pixels[(y - winT) * winW + (x - winL)]
        val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
        if (lum < 120) return false // letters and the black border circuit
        val dr = Color.red(c) - seedR
        val dg = Color.green(c) - seedG
        val db = Color.blue(c) - seedB
        return dr * dr + dg * dg + db * db < 85 * 85
    }

    // Seeds: passable points on a ring just outside the text box plus inside
    // it, so the fill starts inside the balloon even when letters block the
    // centre.
    val visited = BooleanArray(winW * winH)
    val queue = ArrayDeque<Int>()
    fun enqueue(x: Int, y: Int) {
        if (x !in winL..winR || y !in winT..winB) return
        val idx = (y - winT) * winW + (x - winL)
        if (!visited[idx] && passable(x, y)) {
            visited[idx] = true
            queue.addLast(idx)
        }
    }
    var gx = box.left - 4
    while (gx <= box.right + 4) {
        enqueue(gx, box.top - 4); enqueue(gx, box.bottom + 4)
        gx += 4
    }
    var gy = box.top - 4
    while (gy <= box.bottom + 4) {
        enqueue(box.left - 4, gy); enqueue(box.right + 4, gy)
        gy += 4
    }
    var ix = box.left
    while (ix <= box.right) {
        var iy = box.top
        while (iy <= box.bottom) {
            enqueue(ix, iy)
            iy += 5
        }
        ix += 5
    }
    if (queue.isEmpty()) return fallback()

    var minX = Int.MAX_VALUE; var maxX = Int.MIN_VALUE
    var minY = Int.MAX_VALUE; var maxY = Int.MIN_VALUE
    var count = 0
    var touchesWindowEdge = false
    val rowLeft = IntArray(winH) { Int.MAX_VALUE }
    val rowRight = IntArray(winH) { Int.MIN_VALUE }
    val fillSamples = mutableListOf<Int>()
    while (queue.isNotEmpty()) {
        val idx = queue.removeFirst()
        val x = winL + idx % winW
        val y = winT + idx / winW
        count++
        if (x < minX) minX = x
        if (x > maxX) maxX = x
        if (y < minY) minY = y
        if (y > maxY) maxY = y
        if (x == winL || x == winR || y == winT || y == winB) touchesWindowEdge = true
        val rowIdx = y - winT
        if (x < rowLeft[rowIdx]) rowLeft[rowIdx] = x
        if (x > rowRight[rowIdx]) rowRight[rowIdx] = x
        if (count % 37 == 0) fillSamples.add(pixels[idx])
        enqueue(x + 1, y); enqueue(x - 1, y); enqueue(x, y + 1); enqueue(x, y - 1)
    }
    val regionW = (maxX - minX + 1).toFloat()
    val regionH = (maxY - minY + 1).toFloat()
    // Leak checks: region must contain the text, stay within caps and not
    // run to the window edge, which would mean it escaped the balloon.
    // Balloon cut by the panel or page edge: the black circuit does not
    // close inside the image, and the fill legitimately runs to the
    // edge. Accept it when the region still contains the text and stays
    // within caps; the panel border line itself stops the fill, and the
    // mask paints only the visible portion. A leak into artwork would
    // blow past the caps or the area ratio below.
    val boxArea = box.width().toFloat() * box.height()
    if (count < 60) return fallback()
    if (touchesWindowEdge && count > boxArea * 7f) return fallback()
    if (minX > box.left + 4 || maxX < box.right - 4 ||
        minY > box.top + 4 || maxY < box.bottom - 4
    ) return fallback()
    if (regionW > maxW || regionH > maxH) return fallback()

    val fillRatio = count / (regionW * regionH)
    val oval = fillRatio < 0.86f
    val fill = if (fillSamples.size >= 8) {
        Color.rgb(
            fillSamples.map { Color.red(it) }.sorted()[fillSamples.size / 2],
            fillSamples.map { Color.green(it) }.sorted()[fillSamples.size / 2],
            fillSamples.map { Color.blue(it) }.sorted()[fillSamples.size / 2],
        )
    } else {
        Color.rgb(seedR, seedG, seedB)
    }
    // Bounds are the interior itself; expand by 1px to meet the border.
    val maskRows = (minY..maxY).map { y ->
        val l = rowLeft[y - winT]; val r = rowRight[y - winT]
        if (l == Int.MAX_VALUE) -1 to -2 else l to r
    }
    return FireonBalloon(
        RectF(minX - 1f, minY - 1f, maxX + 2f, maxY + 2f),
        oval = oval,
        fill = fill,
        maskTop = minY,
        maskLeft = maskRows.map { it.first }.toIntArray(),
        maskRight = maskRows.map { it.second }.toIntArray(),
    )
}

private fun fireonIsBalloonPixel(color: Int, bgColor: Int): Boolean {
    val lum = 0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)
    val dr = Color.red(color) - Color.red(bgColor)
    val dg = Color.green(color) - Color.green(bgColor)
    val db = Color.blue(color) - Color.blue(bgColor)
    val dist = kotlin.math.sqrt((dr * dr + dg * dg + db * db).toDouble())
    return lum > 175 || dist < 70
}

private fun fireonLightFraction(
    bitmap: Bitmap, bgColor: Int,
    left: Int, top: Int, right: Int, bottom: Int,
): Float {
    var light = 0
    var total = 0
    var y = top.coerceAtLeast(0)
    val yEnd = bottom.coerceAtMost(bitmap.height - 1)
    val xStart = left.coerceAtLeast(0)
    val xEnd = right.coerceAtMost(bitmap.width - 1)
    while (y <= yEnd) {
        var x = xStart
        while (x <= xEnd) {
            total++
            if (fireonIsBalloonPixel(bitmap.getPixel(x, y), bgColor)) light++
            x += 3
        }
        y += 3
    }
    return if (total == 0) 0f else light.toFloat() / total
}

/**
 * Expand from the OCR text box while the strip just outside each side is
 * mostly balloon-colored. The dark balloon outline stops the expansion.
 * Shape comes from the corners of the detected bounds: light corners mean a
 * square box, dark corners with light edge middles mean a round balloon.
 * Returns the balloon bounds and whether it is oval.
 */
fun fireonDetectBalloon(source: Bitmap, box: Rect, bgColor: Int): Pair<RectF, Boolean> {
    // Closed black border first: it defines the balloon whatever its fill
    // color is. Color expansion below is only a fallback.
    val (traced, residuals) = fireonTraceBorder(source, box)
    if (traced != null) {
        val (ovalRes, squareRes, _) = residuals
        val oval = when {
            squareRes - ovalRes > 0.03f -> true
            ovalRes - squareRes > 0.06f -> false
            // Border path ambiguous: fall through to combined scoring on the
            // traced bounds.
            else -> fireonIsOvalBalloon(
                source, bgColor,
                traced.left.toInt(), traced.top.toInt(),
                traced.right.toInt(), traced.bottom.toInt(), box,
            )
        }
        return traced to oval
    }
    val padX = maxOf(6, (box.width() * 0.10f).toInt())
    val padY = maxOf(5, (box.height() * 0.16f).toInt())
    var left = box.left - padX
    var right = box.right + padX
    var top = box.top - padY
    var bottom = box.bottom + padY
    val maxLeft = box.left - (box.width() * 0.95f).toInt()
    val maxRight = box.right + (box.width() * 0.95f).toInt()
    val maxTop = box.top - (box.height() * 1.3f).toInt()
    val maxBottom = box.bottom + (box.height() * 1.3f).toInt()
    val step = 3
    var growLeft = true
    var growRight = true
    var growTop = true
    var growBottom = true
    repeat(220) {
        var moved = false
        if (growLeft && left > maxLeft) {
            if (fireonLightFraction(source, bgColor, left - step, top + 4, left - 1, bottom - 4) > 0.62f) {
                left -= step; moved = true
            } else growLeft = false
        }
        if (growRight && right < maxRight) {
            if (fireonLightFraction(source, bgColor, right + 1, top + 4, right + step, bottom - 4) > 0.62f) {
                right += step; moved = true
            } else growRight = false
        }
        if (growTop && top > maxTop) {
            if (fireonLightFraction(source, bgColor, left + 4, top - step, right - 4, top - 1) > 0.62f) {
                top -= step; moved = true
            } else growTop = false
        }
        if (growBottom && bottom < maxBottom) {
            if (fireonLightFraction(source, bgColor, left + 4, bottom + 1, right - 4, bottom + step) > 0.62f) {
                bottom += step; moved = true
            } else growBottom = false
        }
        if (!moved) return@repeat
    }
    left = left.coerceAtLeast(0)
    top = top.coerceAtLeast(0)
    right = right.coerceAtMost(source.width - 1)
    bottom = bottom.coerceAtMost(source.height - 1)
    val w = (right - left).coerceAtLeast(1)
    val h = (bottom - top).coerceAtLeast(1)
    val oval = fireonIsOvalBalloon(source, bgColor, left, top, right, bottom, box)
    return RectF(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat()) to oval
}


/** Fraction of balloon-colored pixels in a small patch, plus dark-outline presence. */
private fun fireonDarkFraction(
    bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int,
): Float {
    var dark = 0
    var total = 0
    var y = top.coerceAtLeast(0)
    val yEnd = bottom.coerceAtMost(bitmap.height - 1)
    val xStart = left.coerceAtLeast(0)
    val xEnd = right.coerceAtMost(bitmap.width - 1)
    while (y <= yEnd) {
        var x = xStart
        while (x <= xEnd) {
            val c = bitmap.getPixel(x, y)
            val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
            total++
            if (lum < 95) dark++
            x += 2
        }
        y += 2
    }
    return if (total == 0) 0f else dark.toFloat() / total
}

/**
 * Width of the balloon-colored run on one scan row, as a fraction of the
 * detected width. An oval is narrow near the top and bottom rows and wide in
 * the middle; a square box is full width on every row. This survives light
 * backgrounds touching the balloon, where corner samples alone look square.
 */
private fun fireonRowWidthFraction(
    bitmap: Bitmap, bgColor: Int, left: Int, right: Int, y: Int,
): Float {
    if (y !in 0 until bitmap.height) return 0f
    var first = -1
    var last = -1
    var x = left.coerceAtLeast(0)
    val xEnd = right.coerceAtMost(bitmap.width - 1)
    while (x <= xEnd) {
        if (fireonIsBalloonPixel(bitmap.getPixel(x, y), bgColor)) {
            if (first < 0) first = x
            last = x
        }
        x += 2
    }
    if (first < 0) return 0f
    return (last - first).toFloat() / (right - left).coerceAtLeast(1)
}

private fun fireonColumnHeightFraction(
    bitmap: Bitmap, bgColor: Int, top: Int, bottom: Int, x: Int,
): Float {
    if (x !in 0 until bitmap.width) return 0f
    var first = -1
    var last = -1
    var y = top.coerceAtLeast(0)
    val yEnd = bottom.coerceAtMost(bitmap.height - 1)
    while (y <= yEnd) {
        if (fireonIsBalloonPixel(bitmap.getPixel(x, y), bgColor)) {
            if (first < 0) first = y
            last = y
        }
        y += 2
    }
    if (first < 0) return 0f
    return (last - first).toFloat() / (bottom - top).coerceAtLeast(1)
}

/**
 * A speech tail is a narrow balloon-colored wedge sticking out of the bounds,
 * tapering away from the balloon. Narration boxes have no tail.
 */
private fun fireonHasTail(
    bitmap: Bitmap, bgColor: Int, left: Int, top: Int, right: Int, bottom: Int,
): Boolean {
    val w = right - left
    val h = bottom - top
    // Below and above: scan rows outside, look for a light run much narrower
    // than the balloon but clearly present, near the horizontal span.
    for (dir in intArrayOf(1, -1)) {
        var found = 0
        for (i in 1..6) {
            val y = if (dir > 0) bottom + i * 3 else top - i * 3
            val frac = fireonRowWidthFraction(bitmap, bgColor, left, right, y)
            if (frac in 0.04f..0.45f) found++
        }
        if (found >= 3) return true
    }
    for (dir in intArrayOf(1, -1)) {
        var found = 0
        for (i in 1..6) {
            val x = if (dir > 0) right + i * 3 else left - i * 3
            val frac = fireonColumnHeightFraction(bitmap, bgColor, top, bottom, x)
            if (frac in 0.04f..0.45f) found++
        }
        if (found >= 3) return true
    }
    return false
}



/**
 * Trace the closed black border around the letters, whatever the balloon
 * background color is. Rays from the text center, starting outside the text
 * box, stop at the first dark run: that is the border circuit. Returns the
 * bounds of the traced circuit, oval/square residuals and hit count, or null
 * bounds when too few rays found a border.
 */
private fun fireonTraceBorder(
    bitmap: Bitmap, textBox: Rect,
): Pair<RectF?, Triple<Float, Float, Int>> {
    val cx = textBox.centerX().toFloat()
    val cy = textBox.centerY().toFloat()
    val maxR = maxOf(textBox.width(), textBox.height()) * 1.6f + 60f
    val points = mutableListOf<Pair<Float, Float>>()
    val rays = 64
    for (i in 0 until rays) {
        val angle = 2.0 * Math.PI * i / rays
        val dx = kotlin.math.cos(angle).toFloat()
        val dy = kotlin.math.sin(angle).toFloat()
        val startR = minOf(
            if (kotlin.math.abs(dx) > 0.01f) (textBox.width() / 2f + 3f) / kotlin.math.abs(dx) else Float.MAX_VALUE,
            if (kotlin.math.abs(dy) > 0.01f) (textBox.height() / 2f + 3f) / kotlin.math.abs(dy) else Float.MAX_VALUE,
        )
        var darkRun = 0
        var r = startR
        while (r <= maxR) {
            val x = (cx + dx * r).toInt()
            val y = (cy + dy * r).toInt()
            if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) break
            val c = bitmap.getPixel(x, y)
            val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
            if (lum < 95) {
                darkRun++
                if (darkRun >= 2) {
                    points.add(cx + dx * (r - 1.5f) to cy + dy * (r - 1.5f))
                    break
                }
            } else {
                darkRun = 0
            }
            r += 1.5f
        }
    }
    if (points.size < 16) return null to Triple(1f, 1f, points.size)
    // Bounds from percentiles so tail rays and artwork hits do not stretch it.
    val xs = points.map { it.first }.sorted()
    val ys = points.map { it.second }.sorted()
    fun pct(list: List<Float>, f: Float) = list[(list.size * f).toInt().coerceIn(0, list.size - 1)]
    val bounds = RectF(pct(xs, 0.03f), pct(ys, 0.03f), pct(xs, 0.97f), pct(ys, 0.97f))
    if (bounds.width() < textBox.width() * 0.9f || bounds.height() < textBox.height() * 0.9f) {
        return null to Triple(1f, 1f, points.size)
    }
    val bcx = bounds.centerX()
    val bcy = bounds.centerY()
    val halfW = (bounds.width() / 2f).coerceAtLeast(8f)
    val halfH = (bounds.height() / 2f).coerceAtLeast(8f)
    var ovalErr = 0f
    var squareErr = 0f
    var used = 0
    for ((x, y) in points) {
        val u = (x - bcx) / halfW
        val v = (y - bcy) / halfH
        val ellipseDist = kotlin.math.sqrt(u * u + v * v)
        val squareDist = maxOf(kotlin.math.abs(u), kotlin.math.abs(v))
        if (ellipseDist > 1.45f && squareDist > 1.45f) continue
        ovalErr += kotlin.math.abs(ellipseDist - 1f)
        squareErr += kotlin.math.abs(squareDist - 1f)
        used++
    }
    if (used < 12) return null to Triple(1f, 1f, used)
    return bounds to Triple(ovalErr / used, squareErr / used, used)
}

/** Median fill color inside the traced border, ignoring dark letters/border. */
fun fireonSampleInsideBorder(bitmap: Bitmap, bounds: RectF): Int? {
    val samples = mutableListOf<Int>()
    var y = bounds.top.toInt() + 4
    while (y < bounds.bottom - 4) {
        var x = bounds.left.toInt() + 4
        while (x < bounds.right - 4) {
            if (x in 0 until bitmap.width && y in 0 until bitmap.height) {
                val c = bitmap.getPixel(x, y)
                val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
                if (lum > 95) samples.add(c)
            }
            x += 4
        }
        y += 4
    }
    if (samples.size < 12) return null
    val r = samples.map { Color.red(it) }.sorted()[samples.size / 2]
    val g = samples.map { Color.green(it) }.sorted()[samples.size / 2]
    val b = samples.map { Color.blue(it) }.sorted()[samples.size / 2]
    return Color.rgb(r, g, b)
}

/**
 * Principal shape signal, per Julian's observation: every balloon has black
 * letters and a black border. Cast rays from the text center outward, past
 * the text box so letters are skipped, and find the dark border on each ray.
 * The hit points trace the border path: on a round balloon they lie on an
 * ellipse, on a square box they lie on straight edges with corners. Compare
 * residuals against both models; this is immune to light backgrounds behind
 * the balloon, which is what fooled color sampling.
 * Returns oval residual, square residual and hit count.
 */
private fun fireonBorderResiduals(
    bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int, textBox: Rect,
): Triple<Float, Float, Int> {
    val cx = (left + right) / 2f
    val cy = (top + bottom) / 2f
    val halfW = ((right - left) / 2f).coerceAtLeast(8f)
    val halfH = ((bottom - top) / 2f).coerceAtLeast(8f)
    val maxR = kotlin.math.sqrt(halfW * halfW + halfH * halfH) * 1.35f
    var ovalErr = 0f
    var squareErr = 0f
    var hits = 0
    val rays = 48
    for (i in 0 until rays) {
        val angle = 2.0 * Math.PI * i / rays
        val dx = kotlin.math.cos(angle).toFloat()
        val dy = kotlin.math.sin(angle).toFloat()
        // Start just outside the text box along this ray, skipping letters.
        val startR = minOf(
            if (kotlin.math.abs(dx) > 0.01f) (textBox.width() / 2f + 3f) / kotlin.math.abs(dx) else Float.MAX_VALUE,
            if (kotlin.math.abs(dy) > 0.01f) (textBox.height() / 2f + 3f) / kotlin.math.abs(dy) else Float.MAX_VALUE,
        )
        var darkRun = 0
        var hitR = -1f
        var r = startR
        while (r <= maxR) {
            val x = (cx + dx * r).toInt()
            val y = (cy + dy * r).toInt()
            if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) break
            val c = bitmap.getPixel(x, y)
            val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
            if (lum < 95) {
                darkRun++
                if (darkRun >= 2) { hitR = r - 1.5f; break }
            } else {
                darkRun = 0
            }
            r += 1.5f
        }
        if (hitR < 0f) continue
        val u = dx * hitR / halfW
        val v = dy * hitR / halfH
        val ellipseDist = kotlin.math.sqrt(u * u + v * v)
        val squareDist = maxOf(kotlin.math.abs(u), kotlin.math.abs(v))
        // Discard rays escaping through the tail opening or into artwork.
        if (ellipseDist > 1.45f && squareDist > 1.45f) continue
        ovalErr += kotlin.math.abs(ellipseDist - 1f)
        squareErr += kotlin.math.abs(squareDist - 1f)
        hits++
    }
    if (hits == 0) return Triple(1f, 1f, 0)
    return Triple(ovalErr / hits, squareErr / hits, hits)
}

/**
 * Shape decision by scoring many contour samples instead of four corners:
 * corner fill, scan-row/column widths near the edges versus the middle,
 * dark outline arc passing through the corner zones, speech tail, and
 * narration-box proportions. Speech defaults to oval; square needs strong
 * evidence, because a square cover over a round balloon is the visible error.
 */
fun fireonIsOvalBalloon(
    source: Bitmap, bgColor: Int,
    left: Int, top: Int, right: Int, bottom: Int, textBox: Rect,
): Boolean {
    val w = (right - left).coerceAtLeast(1)
    val h = (bottom - top).coerceAtLeast(1)
    val cw = maxOf(6, (w * 0.14f).toInt())
    val ch = maxOf(6, (h * 0.14f).toInt())
    val cornerZones = listOf(
        intArrayOf(left, top, left + cw, top + ch),
        intArrayOf(right - cw, top, right, top + ch),
        intArrayOf(left, bottom - ch, left + cw, bottom),
        intArrayOf(right - cw, bottom - ch, right, bottom),
    )
    val corners = cornerZones.map {
        fireonLightFraction(source, bgColor, it[0], it[1], it[2], it[3])
    }.average().toFloat()
    // Dark arc inside the corner zones (inset from the extreme edge, where a
    // square box keeps its straight outline) means a curved balloon outline.
    val arcCorners = cornerZones.count { z ->
        val insetX = (z[2] - z[0]) / 4
        val insetY = (z[3] - z[1]) / 4
        val dark = fireonDarkFraction(
            source, z[0] + insetX, z[1] + insetY, z[2] - insetX, z[3] - insetY,
        )
        dark in 0.03f..0.45f
    }
    val edgeRows = listOf(
        fireonRowWidthFraction(source, bgColor, left, right, top + (h * 0.06f).toInt()),
        fireonRowWidthFraction(source, bgColor, left, right, bottom - (h * 0.06f).toInt()),
        fireonColumnHeightFraction(source, bgColor, top, bottom, left + (w * 0.06f).toInt()),
        fireonColumnHeightFraction(source, bgColor, top, bottom, right - (w * 0.06f).toInt()),
    ).average().toFloat()
    val midRows = listOf(
        fireonRowWidthFraction(source, bgColor, left, right, top + h / 2),
        fireonColumnHeightFraction(source, bgColor, top, bottom, left + w / 2),
    ).average().toFloat()
    val tail = fireonHasTail(source, bgColor, left, top, right, bottom)
    val wide = w > h * 2.4f
    val touchesEdge = left <= 3 || top <= 3 ||
        right >= source.width - 4 || bottom >= source.height - 4
    // Text filling almost the whole width reads as a narration box; speech
    // text sits centered with clear padding on the sides.
    val textFill = textBox.width().toFloat() / w

    var ovalScore = 0
    var squareScore = 0
    // Black border path is the principal signal.
    val (ovalRes, squareRes, borderHits) =
        fireonBorderResiduals(source, left, top, right, bottom, textBox)
    if (borderHits >= 12) {
        val diff = squareRes - ovalRes
        when {
            diff > 0.06f -> ovalScore += 5
            diff > 0.03f -> ovalScore += 3
            diff < -0.06f -> squareScore += 5
            diff < -0.03f -> squareScore += 3
        }
    }
    if (corners < 0.5f) ovalScore += 3 else if (corners > 0.85f) squareScore += 2
    if (edgeRows < midRows - 0.18f) ovalScore += 3
    else if (edgeRows > 0.92f) squareScore += 2
    if (arcCorners >= 2) ovalScore += 3
    if (tail) ovalScore += 3
    if (wide && corners > 0.55f) squareScore += 2
    if (wide && touchesEdge) squareScore += 1
    if (textFill > 0.88f && corners > 0.7f) squareScore += 1
    // Bias to oval for speech: square only on clearly stronger evidence.
    return squareScore < ovalScore + 2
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

fun fireonSampleBackground(bitmap: Bitmap, box: Rect): Int {
    val samples = mutableListOf<Int>()
    val step = maxOf(4, box.width() / 12)
    var x = box.left
    while (x <= box.right) {
        for (y in intArrayOf(box.top - 6, box.bottom + 6)) {
            if (x in 0 until bitmap.width && y in 0 until bitmap.height) {
                samples.add(bitmap.getPixel(x, y))
            }
        }
        x += step
    }
    var y = box.top
    while (y <= box.bottom) {
        for (xx in intArrayOf(box.left - 6, box.right + 6)) {
            if (xx in 0 until bitmap.width && y in 0 until bitmap.height) {
                samples.add(bitmap.getPixel(xx, y))
            }
        }
        y += step
    }
    if (samples.isEmpty()) return Color.WHITE
    val bright = samples.filter {
        (0.299 * Color.red(it) + 0.587 * Color.green(it) + 0.114 * Color.blue(it)) > 200
    }
    val pool = if (bright.size >= samples.size / 3) bright else samples
    val r = pool.map { Color.red(it) }.sorted()[pool.size / 2]
    val g = pool.map { Color.green(it) }.sorted()[pool.size / 2]
    val b = pool.map { Color.blue(it) }.sorted()[pool.size / 2]
    return Color.rgb(r, g, b)
}

// Balloon shape detection: oval for round balloons, rectangle for square boxes.
