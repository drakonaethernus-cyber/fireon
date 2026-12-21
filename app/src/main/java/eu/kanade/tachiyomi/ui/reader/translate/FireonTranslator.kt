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
    /** Inspection/diagnostic overlay: off by default, draws only. */
    fun inspect(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("inspect", false)
    fun saveInspect(c: Context, inspect: Boolean) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("inspect", inspect).apply()
    }
    fun save(c: Context, key: String, base: String, model: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("api_key", key.trim()).putString("base_url", base.trim())
            .putString("model", model.trim()).apply()
    }
}

/**
 * box = bounds of the original text itself (not the whole balloon).
 * lines = tight bounds of each original line of words, where the tape goes.
 */
data class FireonBlock(
    val text: String,
    val box: Rect,
    val lineHeight: Float,
    val lines: List<Rect> = emptyList(),
    // Original balloons of a linked pair, kept so each one is drawn in its
    // own space with its own fill color, never as one unlimited union.
    val parts: List<FireonBlock> = emptyList(),
)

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
        path + (if (FireonTranslatorPrefs.offline(context)) "#offline" else "#online") +
            "#classif3tape6linked3contain2nooverlap1whitesquare1" + (if (FireonTranslatorPrefs.inspect(context)) "#inspect1" else ""),
    )

fun fireonLoadingCacheFile(context: Context, path: String): File =
    fireonCacheFile(
        context,
        path + "#loading#classif3tape6linked3contain2nooverlap1whitesquare1" +
            (if (FireonTranslatorPrefs.inspect(context)) "#inspect1" else ""),
    )

/**
 * Loading version of a page: same art, every balloon with loading dots
 * on the same tape over the original lines the translation will use. Shown while
 * translation runs, then replaced by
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
        val loadingDrawn = fireonDrawTranslations(src, blocks, blocks.map { "•••" })
        val drawn = if (FireonTranslatorPrefs.inspect(context)) {
            fireonDrawInspection(src, loadingDrawn, blocks, blocks.map { "•••" }, loading = true)
        } else {
            loadingDrawn
        }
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
    // Proven lettering, credits, signs and sound effects are never sent to
    // the translator: asking the model to ignore some numbered items made
    // it also drop short neighbouring speech. They stay original by
    // construction, without a failure mark.
    val translatable = blocks.indices.filter { i ->
        blocks[i].parts.size > 1 || fireonClassify(src, blocks[i]).kind != "letreiro"
    }
    val firstPass = MutableList(blocks.size) { "[IGNORAR]" }
    if (translatable.isNotEmpty()) {
        val texts = translatable.map { blocks[it].text }
        val translated = if (FireonTranslatorPrefs.offline(context)) {
            onStage("Traduzindo no aparelho...")
            fireonTranslateOffline(texts)
        } else {
            fireonTranslateTexts(context, texts)
        }
        translatable.forEachIndexed { k, i ->
            firstPass[i] = translated.getOrNull(k) ?: blocks[i].text
        }
    }
    // Spatial verification before delivering the page: no ordinary text
    // block may be left in English or half in English. Identical narration
    // boxes were having different fates because the AI sometimes answered
    // [IGNORAR], omitted a numbered line (which defaulted to the original
    // text) or returned a fragment mostly untranslated, and the drawing
    // then gave up on that block. Any such block that is not proven
    // lettering/logo/signage is retranslated once, forced, as the single
    // spatial unit it is. Classification failure never leaves English:
    // the fallback is translating with tight tape over the letters.
    val translations = firstPass.toMutableList()
    val forcedAccepted = mutableSetOf<Int>()
    val leftover = blocks.indices.filter { i ->
        fireonNeedsRetranslation(src, blocks[i], translations.getOrNull(i).orEmpty())
    }
    if (leftover.isNotEmpty()) {
        onStage("Completando ${leftover.size} balões...")
        val retryTexts = leftover.map { blocks[it].text }
        val retry = runCatching {
            if (FireonTranslatorPrefs.offline(context)) {
                fireonTranslateOffline(retryTexts)
            } else {
                fireonTranslateTexts(context, retryTexts, force = true)
            }
        }.getOrNull()
        if (retry != null) {
            leftover.forEachIndexed { k, i ->
                val candidate = retry.getOrNull(k)?.trim().orEmpty()
                if (candidate.isNotBlank() &&
                    !candidate.equals("[IGNORAR]", ignoreCase = true) &&
                    !candidate.equals(blocks[i].text, ignoreCase = true)
                ) {
                    translations[i] = candidate
                    forcedAccepted.add(i)
                }
            }
        }
    }
    onStage("Desenhando nos balões...")
    val translatedDrawn = fireonDrawTranslations(src, blocks, translations)
    val drawn = if (FireonTranslatorPrefs.inspect(context)) {
        fireonDrawInspection(src, translatedDrawn, blocks, translations, forcedAccepted)
    } else {
        translatedDrawn
    }
    runCatching {
        FileOutputStream(cache).use { drawn.compress(Bitmap.CompressFormat.JPEG, 88, it) }
    }
    fireonMemoryCache.put(key, drawn)
    src to drawn
}

/**
 * A block still needs translation when its result is blank, marked
 * ignorable, identical to the original, or still mostly the original
 * words (half-translated fragment). Proven lettering, logos and sound
 * effects are the only text allowed to stay original.
 */
private fun fireonNeedsRetranslation(
    bitmap: Bitmap,
    block: FireonBlock,
    translation: String,
): Boolean {
    if (block.parts.size > 1) {
        // Linked pair is checked as its parts would be drawn.
        return block.parts.any { fireonNeedsRetranslation(bitmap, it, translation) } &&
            (translation.isBlank() || translation.equals("[IGNORAR]", ignoreCase = true) ||
                translation.equals(block.text, ignoreCase = true))
    }
    // Forced retranslation is for real speech and narration, and also
    // for arte blocks that read as speech: a small balloon whose border
    // could not be proven lands in arte, and excusing arte wholesale
    // left small balloons like TO SWIPING RIGHT in English with no
    // tape at all. Proven lettering, credits, signs, titles, names
    // and sound effects are classified letreiro before this point and
    // may stay original without being treated as a failure. A lone
    // arte word is still excused, as it is usually a name or sign.
    // Short speech counts: size alone never excuses a balloon.
    val kind = fireonClassify(bitmap, block).kind
    if (kind == "letreiro") return false
    val wordCount = block.text.lowercase()
        .split(Regex("[^\\p{L}]+")).count { it.isNotEmpty() }
    if (kind == "arte" && wordCount < 2) return false
    if (block.text.count { it.isLetter() } < 2) return false
    val t = translation.trim()
    if (t.isBlank() || t.equals("[IGNORAR]", ignoreCase = true)) return true
    if (t.equals(block.text, ignoreCase = true)) return true
    // Half in English: original words survived inside the Portuguese,
    // like LIE TO YOU left standing in a half-translated balloon.
    // Three-letter words count, two survivors are enough even when
    // they are a minority of a longer balloon, and a surviving
    // English marker word alone already proves the fragment.
    val originalWords = block.text.lowercase()
        .split(Regex("[^\\p{L}]+")).filter { it.length >= 3 }
    if (originalWords.isNotEmpty()) {
        val translatedWords = t.lowercase()
            .split(Regex("[^\\p{L}]+")).toSet()
        val survived = originalWords.count { it in translatedWords }
        if (survived >= 2 &&
            survived.toFloat() / originalWords.size >= 0.34f
        ) {
            return true
        }
        if (survived >= 1 && originalWords.size <= 2) return true
        val englishMarkers = setOf(
            "the", "you", "your", "and", "with", "from", "this", "that",
            "what", "when", "where", "have", "will", "would", "never",
            "lie", "right", "left",
        )
        if (englishMarkers.any { it in originalWords && it in translatedWords }) {
            return true
        }
    }
    return false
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
                    val lineBoxes = b.lines.mapNotNull { it.boundingBox }
                        .sortedWith(compareBy({ it.top }, { it.left }))
                    val lines = lineBoxes.size.coerceAtLeast(1)
                    FireonBlock(text, box, box.height().toFloat() / lines, lineBoxes)
                }
                if (cont.isActive) cont.resume(blocks)
            }
            .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
    }
    val inv = 1f / scale
    val scaled = if (scale < 1f) {
        raw.map { b ->
            fun scaledRect(r: Rect) = Rect(
                (r.left * inv).toInt(), (r.top * inv).toInt(),
                (r.right * inv).toInt(), (r.bottom * inv).toInt(),
            )
            FireonBlock(
                b.text,
                scaledRect(b.box),
                b.lineHeight * inv,
                b.lines.map { scaledRect(it) },
            )
        }
    } else {
        raw
    }
    return fireonMergeLinkedBubbles(bitmap, fireonGroupBlocks(bitmap, scaled))
}

/**
 * Merge only blocks that clearly belong to the same balloon: strong horizontal
 * overlap and a small vertical gap. Loose merging was creating giant boxes
 * covering whole panels.
 */
fun fireonGroupBlocks(bitmap: Bitmap, raw: List<FireonBlock>): List<FireonBlock> {
    if (raw.size < 2) return raw
    val sorted = raw.sortedWith(compareBy({ it.box.top }, { it.box.left }))
    // Own closed border of each block, when it can be traced. Two blocks
    // whose borders are clearly different balloons or boxes are never fused
    // here: a stacked chain of balloons has small vertical gaps and strong
    // horizontal overlap, exactly like lines of one balloon, and fusing it
    // into one union was painting gray tape across the whole chain. Split
    // OCR pieces of the same balloon trace near-identical bounds and still
    // merge. Linked interrupting bubbles merge later, keeping their parts.
    val classifications = sorted.map { fireonClassify(bitmap, it) }
    val narrationBounds = classifications.map {
        if (it.kind == "caixa") it.bounds else null
    }
    val ownBounds = classifications.map { it.bounds }
    fun borderOverlapRatio(a: RectF, b: RectF): Float {
        val overlapW = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val overlapH = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (overlapW <= 0f || overlapH <= 0f) return 0f
        val smaller = minOf(a.width() * a.height(), b.width() * b.height())
            .coerceAtLeast(1f)
        return overlapW * overlapH / smaller
    }
    fun sameBorder(a: RectF?, b: RectF?): Boolean {
        if (a == null || b == null) return true
        // Fragments of one balloon trace imperfect versions of the same
        // closed circuit: centers close, sizes in the same family, or one
        // traced circuit mostly inside the other. Distinct balloons in a
        // chain overlap far less than this.
        if (borderOverlapRatio(a, b) >= 0.55f) return true
        val centerDist = kotlin.math.hypot(
            (a.centerX() - b.centerX()).toDouble(),
            (a.centerY() - b.centerY()).toDouble(),
        )
        val minSize = minOf(a.width(), a.height(), b.width(), b.height())
            .coerceAtLeast(1f)
        val widthRatio = a.width() / b.width().coerceAtLeast(1f)
        val heightRatio = a.height() / b.height().coerceAtLeast(1f)
        return centerDist < minSize * 0.65f &&
            widthRatio in 0.45f..2.2f && heightRatio in 0.45f..2.2f
    }
    fun distinctBorders(a: RectF?, b: RectF?): Boolean =
        a != null && b != null && !sameBorder(a, b) &&
            borderOverlapRatio(a, b) < 0.35f
    // A dark border arc crossing between two stacked text blocks means
    // they are separate balloons, even when the border is too thin to
    // trace. Lines of one balloon have only blank fill between them.
    fun borderBetween(a: Rect, b: Rect): Boolean {
        // Only the empty gap between stacked blocks is scanned. Scanning
        // through the blocks themselves found letters and balloon arcs
        // inside one balloon and kept its fragments apart.
        val upper = if (a.top <= b.top) a else b
        val lower = if (a.top <= b.top) b else a
        if (lower.top - upper.bottom < 3) return false
        val overlapLeft = maxOf(a.left, b.left)
        val overlapRight = minOf(a.right, b.right)
        if (overlapRight - overlapLeft < 24) return false
        val inset = (overlapRight - overlapLeft) / 10
        var y = (upper.bottom + 1).coerceAtLeast(0)
        val yLimit = (lower.top - 1).coerceAtMost(bitmap.height - 1)
        while (y <= yLimit) {
            var dark = 0
            var total = 0
            var x = overlapLeft + inset
            while (x <= overlapRight - inset) {
                total++
                if (fireonLuminance(bitmap.getPixel(x, y)) < 150) dark++
                x += 2
            }
            if (total > 0 && dark.toFloat() / total >= 0.6f) return true
            y++
        }
        return false
    }
    fun borderBetweenSide(a: Rect, b: Rect): Boolean {
        val leftBlock = if (a.left <= b.left) a else b
        val rightBlock = if (a.left <= b.left) b else a
        if (rightBlock.left - leftBlock.right < 3) return false
        val overlapTop = maxOf(a.top, b.top)
        val overlapBottom = minOf(a.bottom, b.bottom)
        if (overlapBottom - overlapTop < 16) return false
        val inset = (overlapBottom - overlapTop) / 10
        var x = (leftBlock.right + 1).coerceAtLeast(0)
        val xLimit = (rightBlock.left - 1).coerceAtMost(bitmap.width - 1)
        while (x <= xLimit) {
            var dark = 0
            var total = 0
            var y = overlapTop + inset
            while (y <= overlapBottom - inset) {
                total++
                if (fireonLuminance(bitmap.getPixel(x, y)) < 150) dark++
                y += 2
            }
            if (total > 0 && dark.toFloat() / total >= 0.6f) return true
            x++
        }
        return false
    }
    val groups = mutableListOf<MutableList<FireonBlock>>()
    val groupBounds = mutableListOf<MutableList<RectF?>>()
    for ((index, block) in sorted.withIndex()) {
        // Fragments inside the same proven closed border are one balloon
        // or one box, whatever the gap or overlap between the OCR pieces:
        // one balloon, one block, one whole translation. Distinct proven
        // borders never merge here, so a stacked chain stays separate.
        val provenIndex = groups.indices.firstOrNull { gi ->
            val memberBounds = groupBounds[gi]
            ownBounds[index] != null &&
                memberBounds.any { it != null && sameBorder(it, ownBounds[index]) } &&
                memberBounds.all { it == null || sameBorder(it, ownBounds[index]) }
        } ?: groups.indices.firstOrNull { gi ->
            // A fragment whose center sits inside another fragment's proven
            // border belongs to that balloon even if its own border could
            // not be traced.
            groupBounds[gi].any { b ->
                b != null && block.box.exactCenterX() in b.left..b.right &&
                    block.box.exactCenterY() in b.top..b.bottom
            } && groupBounds[gi].all {
                !distinctBorders(it, ownBounds[index])
            }
        }
        val targetIndex = provenIndex ?: groups.indices.firstOrNull { gi ->
            val group = groups[gi]
            val union = group.fold(Rect(group[0].box)) { acc, b -> acc.union(b.box); acc }
            val gapY = maxOf(block.box.top - union.bottom, union.top - block.box.bottom)
            val overlapX = minOf(block.box.right, union.right) - maxOf(block.box.left, union.left)
            val minWidth = minOf(block.box.width(), union.width()).coerceAtLeast(1)
            // A narration box is one spatial unit: OCR fragments inside
            // the same proven box always merge, whatever the line gap, so
            // the box translates whole and never half in English. Stacked
            // fragments of one box also get a wider gap allowance; a dark
            // border between blocks (chain balloons, separate boxes)
            // still keeps them apart below.
            ((gapY <= block.lineHeight * 1.6f &&
                (overlapX > minWidth * 0.18f ||
                    kotlin.math.abs(block.box.exactCenterX() - union.exactCenterX()) <
                    maxOf(block.box.width(), union.width()) * 0.45f)) ||
                (gapY <= block.lineHeight * 2.2f && group.indices.any { mi ->
                    val memberIndex = sorted.indexOf(group[mi])
                    narrationBounds[memberIndex] != null &&
                        narrationBounds[index] != null &&
                        sameBorder(narrationBounds[memberIndex], narrationBounds[index])
                })) &&
                group.indices.all { mi ->
                    val memberBounds = groupBounds[gi][mi]
                    val provenSame = memberBounds != null &&
                        ownBounds[index] != null &&
                        sameBorder(memberBounds, ownBounds[index])
                    provenSame ||
                        (!distinctBorders(memberBounds, ownBounds[index]) &&
                            !borderBetween(group[mi].box, block.box) &&
                            !borderBetweenSide(group[mi].box, block.box))
                }
        }
        val target = targetIndex?.let { groups[it] }
        if (target != null && targetIndex != null) {
            target.add(block)
            groupBounds[targetIndex].add(ownBounds[index])
        } else {
            groups.add(mutableListOf(block))
            groupBounds.add(mutableListOf(ownBounds[index]))
        }
    }
    // Second pass: groups that ended up apart but share the same proven
    // closed border, or whose text sits inside the other's border, are
    // fragments of one balloon and fuse. Distinct borders stay apart.
    var merged = true
    while (merged && groups.size > 1) {
        merged = false
        outer@ for (i in groups.indices) {
            for (j in i + 1 until groups.size) {
                val aBounds = groupBounds[i].filterNotNull()
                val bBounds = groupBounds[j].filterNotNull()
                val sameProven = aBounds.any { a ->
                    bBounds.any { b -> sameBorder(a, b) }
                } && aBounds.all { a -> bBounds.all { b -> sameBorder(a, b) } }
                val centerInside = groups[j].any { frag ->
                    aBounds.any { b ->
                        frag.box.exactCenterX() in b.left..b.right &&
                            frag.box.exactCenterY() in b.top..b.bottom
                    }
                } || groups[i].any { frag ->
                    bBounds.any { b ->
                        frag.box.exactCenterX() in b.left..b.right &&
                            frag.box.exactCenterY() in b.top..b.bottom
                    }
                }
                val distinctProven = aBounds.isNotEmpty() && bBounds.isNotEmpty() &&
                    aBounds.any { a -> bBounds.any { b -> distinctBorders(a, b) } }
                if ((sameProven || centerInside) && !distinctProven) {
                    groups[i].addAll(groups[j])
                    groupBounds[i].addAll(groupBounds[j])
                    groups.removeAt(j)
                    groupBounds.removeAt(j)
                    merged = true
                    break@outer
                }
            }
        }
    }
    return groups.map { group ->
        val ordered = group.sortedWith(compareBy({ it.box.top }, { it.box.left }))
        val union = ordered.fold(Rect(ordered[0].box)) { acc, b -> acc.union(b.box); acc }
        FireonBlock(
            ordered.joinToString(" ") { it.text },
            union,
            ordered.map { it.lineHeight }.average().toFloat(),
            ordered.flatMap { it.lines }
                .sortedWith(compareBy({ it.top }, { it.left })),
        )
    }
}

/**
 * Linked bubbles as one, only when one bubble actually interrupts the
 * other: the traced closed black borders of the two balloons overlap
 * substantially, one eating a piece of the other, as in a speech split
 * across two joined bubbles. Those become a single block, one cover and
 * one translation, instead of two covers fighting over the shared piece.
 * Bubbles that merely sit near each other, with borders that do not
 * interrupt, stay separate exactly as before. When a border cannot be
 * traced, nothing merges: interruption has to be proven, not guessed.
 */
fun fireonMergeLinkedBubbles(bitmap: Bitmap, blocks: List<FireonBlock>): List<FireonBlock> {
    if (blocks.size < 2) return blocks
    val classifications = blocks.map { fireonClassify(bitmap, it) }
    val bounds = classifications.map { it.bounds }
    val kinds = classifications.map { it.kind }
    val groupSize = IntArray(blocks.size) { 1 }
    val parent = IntArray(blocks.size) { it }
    fun root(i: Int): Int {
        var r = i
        while (parent[r] != r) r = parent[r]
        return r
    }
    for (i in blocks.indices) {
        val a = bounds[i] ?: continue
        for (j in i + 1 until blocks.size) {
            val b = bounds[j] ?: continue
            val overlapW = minOf(a.right, b.right) - maxOf(a.left, b.left)
            val overlapH = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
            if (overlapW <= 0f || overlapH <= 0f) continue
            val minW = minOf(a.width(), b.width()).coerceAtLeast(1f)
            val minH = minOf(a.height(), b.height()).coerceAtLeast(1f)
            val minArea = minOf(a.width() * a.height(), b.width() * b.height())
                .coerceAtLeast(1f)
            // Real interruption: one bubble eats a clear piece of the
            // other in both dimensions. The earlier cut was so strict
            // that the interrupting pair at the foot of a page stayed
            // separate and their translations fought over the shared
            // space. A stacked chain overlaps mostly in width with only
            // a sliver of height, and side neighbours the reverse, so
            // requiring both dimensions still keeps them separate.
            val interrupts = overlapW > minW * 0.26f &&
                overlapH > minH * 0.18f &&
                overlapW * overlapH > minArea * 0.08f
            // Pairwise only: a whole stacked chain must not collapse into
            // one unlimited block through transitivity. Proven closed
            // borders that interrupt are linked even when one side was
            // mislabelled caixa by its straight sides; lettering never is.
            if (interrupts && kinds[i] != "letreiro" && kinds[j] != "letreiro" &&
                !(kinds[i] == "caixa" && kinds[j] == "caixa") &&
                groupSize[root(i)] == 1 && groupSize[root(j)] == 1
            ) {
                parent[root(j)] = root(i)
                groupSize[root(i)] = 2
            }
        }
    }
    val groups = blocks.indices.groupBy { root(it) }.values
    if (groups.size == blocks.size) return blocks
    return groups.map { indices ->
        val group = indices.map { blocks[it] }
            .sortedWith(compareBy({ it.box.top }, { it.box.left }))
        if (group.size == 1) return@map group[0]
        val union = group.fold(Rect(group[0].box)) { acc, b -> acc.union(b.box); acc }
        FireonBlock(
            group.joinToString(" ") { it.text },
            union,
            group.map { it.lineHeight }.average().toFloat(),
            group.flatMap { it.lines }
                .sortedWith(compareBy({ it.top }, { it.left })),
            parts = group,
        )
    }.sortedWith(compareBy({ it.box.top }, { it.box.left }))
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

fun fireonTranslateTexts(context: Context, texts: List<String>, force: Boolean = false): List<String> {
    val key = FireonTranslatorPrefs.apiKey(context)
    require(key.isNotBlank()) { "Configure a chave de API em Configurações > AI translator" }
    val base = FireonTranslatorPrefs.baseUrl(context).trimEnd('/')
    val model = FireonTranslatorPrefs.model(context)
    val numbered = texts.mapIndexed { i, t -> "${i + 1}. $t" }.joinToString("\n")
    val prompt = if (force) {
        "Os itens numerados abaixo são falas ou caixas de narração de HQ, nunca " +
            "letreiro. Traduza TODOS integralmente para português brasileiro natural e " +
            "curto, sem omitir nenhuma linha nem parte, nunca responda [IGNORAR] e " +
            "nunca repita o inglês. Responda só as linhas numeradas, sem aspas.\n\n$numbered"
    } else {
        "Traduza cada fala numerada de HQ para português brasileiro natural e o mais " +
            "curto possível, para caber no mesmo balão sem crescer, mantendo tom e nomes. " +
            "Traduza integralmente, sem omitir nenhuma linha nem parte. " +
            "Se a tradução ficar longa, encurte preservando o significado. Caixas de narração e " +
            "pensamento também são falas: traduza sempre, nunca ignore. Balão pequeno " +
            "e fala gritada ou estilizada também são falas: traduza sempre, nunca " +
            "ignore por tamanho nem por estilo da letra. Só responda " +
            "[IGNORAR] para letreiro, logo, placa de loja, título, créditos " +
            "(autor, editor, desenhista), nome próprio sozinho ou efeito sonoro " +
            "(onomatopeia). " +
            "Responda só as linhas numeradas, sem aspas.\n\n$numbered"
    }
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
    var lastIdx = -1
    for (line in lines) {
        val m = Regex("^(\\d+)[.)\\-:]\\s*(.*)$").find(line)
        if (m == null) {
            // Wrapped continuation of the previous numbered translation:
            // keep it instead of dropping half the balloon.
            if (lastIdx in result.indices && result[lastIdx] != texts[lastIdx]) {
                result[lastIdx] = result[lastIdx] + " " + line
            }
            continue
        }
        val idx = m.groupValues[1].toIntOrNull()?.minus(1) ?: continue
        if (idx in result.indices && m.groupValues[2].isNotBlank()) {
            result[idx] = m.groupValues[2]
            lastIdx = idx
        }
    }
    return result
}

/**
 * Tape over the letters, nothing else. Retry build after Maven 429. No shape is drawn and no big block
 * is erased: for each original line of words, one tight rectangular tape,
 * exactly the height and width of that line's letters, painted with the
 * balloon's own fill color, erases just those letters. The rest of the
 * balloon, its border, curvature and tail stay the artist's own. The
 * Portuguese is written over the tape, adapting to the space the original
 * lines already occupy: rewrap first, then shrink the font, then tighten
 * line spacing. Tape never grows past the line, never leaves the balloon
 * and never covers the panel, the art or a face.
 */
fun fireonDrawTranslations(source: Bitmap, blocks: List<FireonBlock>, translations: List<String>): Bitmap {
    val out = source.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = Canvas(out)
    val bg = Paint(Paint.ANTI_ALIAS_FLAG)
    val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    // Julian's permanent rule: translation letters never overlap each
    // other, and the white tape never goes over translation letters
    // already written. Tape may cover leftover English. So every
    // block is planned first, reserving the exact bounds its
    // Portuguese will occupy and shrinking, rewrapping, shifting or
    // shortening until it disputes no space with an earlier plan;
    // then ALL tapes are painted, and only then ALL Portuguese on
    // top. No later tape can erase an earlier translation.
    val plans = mutableListOf<FireonDrawPlan>()
    blocks.forEachIndexed { i, block ->
        fireonPlanBlock(
            source, block,
            translations.getOrNull(i)?.trim().orEmpty(), tp, plans,
        )
    }
    plans.forEach { plan ->
        canvas.save()
        canvas.clipPath(plan.clipPath)
        plan.tapes.forEach { (rect, color) ->
            bg.color = color
            canvas.drawRect(rect, bg)
        }
        canvas.restore()
    }
    plans.forEach { plan ->
        canvas.save()
        canvas.clipPath(plan.clipPath)
        tp.textSize = plan.size
        tp.color = plan.textColor
        val lineH = plan.size * plan.spacing
        var y = plan.cy - (plan.lines.size - 1) * lineH / 2 + plan.size * 0.35f
        for (line in plan.lines) {
            canvas.drawText(line, plan.cx, y, tp)
            y += lineH
        }
        canvas.restore()
    }
    return out
}

/** One planned block: its tapes, its clip and its Portuguese bounds. */
private data class FireonDrawPlan(
    val tapes: List<Pair<RectF, Int>>,
    val clipPath: android.graphics.Path,
    val lines: List<String>,
    val cx: Float,
    val cy: Float,
    val size: Float,
    val spacing: Float,
    val textColor: Int,
    val textBounds: RectF,
)

/**
 * Inspection/diagnostic overlay. Draws only, on top of the already drawn
 * translated page: it never changes OCR, grouping, translation or tape.
 * Each block gets a numbered outline, its OCR lines dashed inside, and a
 * short label with the kind of block, the decision taken for it and the
 * first words the OCR read, so a screenshot shows what the app saw.
 *
 * Colors: green translated, orange forced retranslation, blue linked
 * pair, purple ignored lettering, red failed, gray still loading.
 */
fun fireonDrawInspection(
    source: Bitmap,
    drawn: Bitmap,
    blocks: List<FireonBlock>,
    translations: List<String>,
    forced: Set<Int> = emptySet(),
    loading: Boolean = false,
): Bitmap {
    val out = drawn.copy(Bitmap.Config.ARGB_8888, true)
    val canvas = Canvas(out)
    val unit = (maxOf(out.width, out.height) / 1400f).coerceIn(0.55f, 1.6f)
    val labelSize = 30f * unit
    val snippetSize = 23f * unit
    val pad = 8f * unit

    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * unit
    }
    val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * unit
        pathEffect = android.graphics.DashPathEffect(
            floatArrayOf(10f * unit, 7f * unit),
            0f,
        )
    }
    val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = labelSize
    }
    val snippetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.SANS_SERIF
        textSize = snippetSize
    }

    fun textColorFor(bg: Int): Int =
        if (fireonLuminance(bg) > 150) Color.BLACK else Color.WHITE

    // Legend, top-left, so the screenshot explains itself.
    val legend = listOf(
        Color.rgb(0, 166, 81) to "traduzido",
        Color.rgb(255, 145, 0) to "retraduzido forçado",
        Color.rgb(41, 121, 255) to "ligado (bolhas juntas)",
        Color.rgb(170, 0, 255) to "ignorado letreiro",
        Color.rgb(213, 0, 0) to "falhou / ficou inglês",
        Color.rgb(117, 117, 117) to "carregando",
    )
    val legendTitle = "INSPEÇÃO: bloco, tipo, decisão, OCR"
    val legendFoot = "tracejado = linhas do OCR"
    val legendTextW = maxOf(
        labelPaint.measureText(legendTitle),
        legend.maxOf { snippetPaint.measureText(it.second) } + 34f * unit,
        snippetPaint.measureText(legendFoot),
    )
    val legendRowH = snippetSize * 1.35f
    val legendH = pad * 2 + labelSize * 1.3f + legend.size * legendRowH + legendRowH
    fillPaint.color = Color.argb(215, 0, 0, 0)
    canvas.drawRect(0f, 0f, legendTextW + pad * 2, legendH, fillPaint)
    labelPaint.color = Color.WHITE
    var ly = pad + labelSize
    canvas.drawText(legendTitle, pad, ly, labelPaint)
    ly += labelSize * 0.3f
    for ((color, name) in legend) {
        ly += legendRowH
        fillPaint.color = color
        canvas.drawRect(pad, ly - snippetSize, pad + 24f * unit, ly - snippetSize * 0.15f, fillPaint)
        snippetPaint.color = Color.WHITE
        canvas.drawText(name, pad + 34f * unit, ly, snippetPaint)
    }
    ly += legendRowH
    snippetPaint.color = Color.WHITE
    canvas.drawText(legendFoot, pad, ly, snippetPaint)

    val classifications = blocks.map {
        if (it.parts.size > 1) null else fireonClassify(source, it)
    }
    blocks.forEachIndexed { i, block ->
        val translation = translations.getOrNull(i)?.trim().orEmpty()
        val cls = classifications[i]
        val kind0 = cls?.kind ?: "ligado"
        val lettering = kind0 == "letreiro"
        val untranslated = translation.isBlank() ||
            translation.equals("[IGNORAR]", ignoreCase = true) ||
            translation.equals(block.text, ignoreCase = true)
        // Failure is only for real speech and narration left in English.
        // Art and lettering staying original is an ignore, not a failure.
        val failed = !loading && (kind0 == "fala" || kind0 == "caixa" ||
            block.parts.size > 1) &&
            (untranslated || fireonNeedsRetranslation(source, block, translation))
        val ignored = !loading && !failed &&
            (lettering || (kind0 == "arte" && untranslated))
        val (decision, color) = when {
            loading -> "carregando" to Color.rgb(117, 117, 117)
            ignored -> "ignorado letreiro" to Color.rgb(170, 0, 255)
            failed -> "falhou" to Color.rgb(213, 0, 0)
            i in forced -> "retraduzido" to Color.rgb(255, 145, 0)
            block.parts.size > 1 -> "ligado traduzido" to Color.rgb(41, 121, 255)
            else -> "traduzido" to Color.rgb(0, 166, 81)
        }
        val kind = kind0
        // Chain only for speech balloons stacked touching each other with
        // distinct proven borders. Narration boxes and ordinary nearby
        // balloons are not a chain.
        val chain = kind0 == "fala" && cls?.bounds != null &&
            blocks.indices.any { j ->
                if (j == i) return@any false
                val otherCls = classifications[j] ?: return@any false
                if (otherCls.kind != "fala") return@any false
                val a = cls?.bounds ?: return@any false
                val b = otherCls.bounds ?: return@any false
                val overlapX = minOf(a.right, b.right) - maxOf(a.left, b.left)
                val gapY = maxOf(b.top - a.bottom, a.top - b.bottom)
                overlapX > minOf(a.width(), b.width()) * 0.3f &&
                    gapY >= -block.lineHeight * 0.25f &&
                    gapY <= block.lineHeight * 0.45f
            }
        val kindLabel = if (chain) "$kind/cadeia" else kind

        // Block outline with a translucent wash of the decision color.
        val outline = RectF(
            block.box.left - 6f * unit,
            block.box.top - 6f * unit,
            block.box.right + 6f * unit,
            block.box.bottom + 6f * unit,
        )
        fillPaint.color = Color.argb(
            34,
            Color.red(color),
            Color.green(color),
            Color.blue(color),
        )
        canvas.drawRect(outline, fillPaint)
        strokePaint.color = color
        canvas.drawRect(outline, strokePaint)

        // OCR lines, dashed, inside the block (or inside each part).
        linePaint.color = color
        val lineOwners = if (block.parts.size > 1) block.parts else listOf(block)
        for (owner in lineOwners) {
            for (line in owner.lines) {
                canvas.drawRect(RectF(line), linePaint)
            }
        }

        // Linked pair: each original balloon outlined and lettered, so
        // the split of one translation across parts is visible.
        if (block.parts.size > 1) {
            block.parts.forEachIndexed { p, part ->
                val partRect = RectF(
                    part.box.left - 3f * unit,
                    part.box.top - 3f * unit,
                    part.box.right + 3f * unit,
                    part.box.bottom + 3f * unit,
                )
                strokePaint.color = color
                canvas.drawRect(partRect, strokePaint)
                val tag = "${i + 1}${'a' + p}"
                val tagW = snippetPaint.measureText(tag) + pad
                val tagH = snippetSize * 1.35f
                val tagX = partRect.left.coerceIn(0f, maxOf(0f, out.width - tagW))
                val tagY = (partRect.top - tagH).coerceAtLeast(0f)
                fillPaint.color = color
                canvas.drawRect(tagX, tagY, tagX + tagW, tagY + tagH, fillPaint)
                snippetPaint.color = textColorFor(color)
                canvas.drawText(tag, tagX + pad / 2, tagY + snippetSize, snippetPaint)
            }
        }

        // Label: number, kind, decision, then the OCR reading.
        val title = "#${i + 1} $kindLabel $decision"
        val snippet = block.text.replace(Regex("\\s+"), " ").trim()
            .let { if (it.length > 36) it.take(36) + "…" else it }
        val labelW = maxOf(
            labelPaint.measureText(title),
            snippetPaint.measureText(snippet),
        ) + pad * 2
        val labelH = pad * 2 + labelSize + snippetSize * 1.25f
        val labelX = outline.left.coerceIn(0f, maxOf(0f, out.width - labelW))
        var labelY = outline.top - labelH - 4f * unit
        if (labelY < 0f) labelY = outline.top + 4f * unit
        labelY = labelY.coerceIn(0f, maxOf(0f, out.height - labelH))
        fillPaint.color = color
        canvas.drawRect(labelX, labelY, labelX + labelW, labelY + labelH, fillPaint)
        labelPaint.color = textColorFor(color)
        canvas.drawText(title, labelX + pad, labelY + pad + labelSize * 0.85f, labelPaint)
        snippetPaint.color = textColorFor(color)
        canvas.drawText(
            snippet,
            labelX + pad,
            labelY + pad + labelSize + snippetSize,
            snippetPaint,
        )

        // Big number badge on the block corner.
        val radius = labelSize * 0.8f
        val badgeX = outline.left.coerceIn(radius, maxOf(radius, out.width - radius))
        val badgeY = outline.top.coerceIn(radius, maxOf(radius, out.height - radius))
        fillPaint.color = color
        canvas.drawCircle(badgeX, badgeY, radius, fillPaint)
        labelPaint.color = textColorFor(color)
        labelPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(
            "${i + 1}",
            badgeX,
            badgeY + labelSize * 0.36f,
            labelPaint,
        )
        labelPaint.textAlign = Paint.Align.LEFT
    }
    return out
}

/** Kind of one block for the inspection label, same signals as drawing. */
private fun fireonInspectionKind(source: Bitmap, block: FireonBlock): String =
    fireonClassify(source, block).kind

/**
 * Split one translation across the original balloons of a linked pair, in
 * proportion to how much each balloon originally said, so every part keeps
 * its own share inside its own balloon.
 */
private fun fireonSplitTranslation(text: String, parts: List<FireonBlock>): List<String> {
    val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.size < parts.size) {
        return parts.mapIndexed { i, _ -> if (i == 0) text else "•••" }
    }
    val weights = parts.map {
        it.text.split(Regex("\\s+")).count { w -> w.isNotEmpty() }.coerceAtLeast(1)
    }
    val totalWeight = weights.sum().coerceAtLeast(1)
    val result = mutableListOf<String>()
    var start = 0
    var weightSoFar = 0
    for (i in parts.indices) {
        if (i == parts.lastIndex) {
            result.add(words.subList(start, words.size).joinToString(" "))
        } else {
            weightSoFar += weights[i]
            val ideal = (words.size * weightSoFar / totalWeight)
            val end = ideal.coerceIn(start + 1, words.size - (parts.size - i - 1))
            result.add(words.subList(start, end).joinToString(" "))
            start = end
        }
    }
    return result
}

private fun fireonPlanBlock(
    source: Bitmap,
    block: FireonBlock,
    text: String,
    tp: Paint,
    plans: MutableList<FireonDrawPlan>,
) {
        if (text.isBlank() || text.equals("[IGNORAR]", ignoreCase = true)) return
        // Linked pair: one translation, but each original balloon is drawn
        // in its own space, with its own fill color and its own clip, so
        // tape from one never invades the other and Portuguese never leaks
        // outside its balloon. Loading dots go to every part.
        if (block.parts.size > 1) {
            val shares = if (text.all { it == '•' || it == ' ' }) {
                block.parts.map { text }
            } else {
                fireonSplitTranslation(text, block.parts)
            }
            block.parts.forEachIndexed { i, part ->
                fireonPlanBlock(source, part, shares[i], tp, plans)
            }
            return
        }
        if (text.equals(block.text, ignoreCase = true)) return
        // One classification for drawing, inspection and verification:
        // fala is a closed curved or rounded border around the letters,
        // caixa is a straight border with square corners, arte has no
        // closed border, letreiro is credits, sign, title or sound.
        val cls = fireonClassify(source, block)
        if (cls.kind == "letreiro") return

        // Original balloon limits, only as a clip so tape can never jump
        // outside the balloon over the panel, art or faces.
        val sampledBg = fireonSampleBackground(source, block.box)
        val narrationBounds = if (cls.kind == "caixa") cls.bounds else null
        val (balloon, oval) = when {
            narrationBounds != null -> narrationBounds to false
            cls.bounds != null -> cls.bounds to cls.oval
            else -> fireonDetectBalloon(source, block.box, sampledBg)
        }
        val reliable = narrationBounds != null || cls.kind == "fala" ||
            (balloon.width() <= block.box.width() * 2.2f &&
                balloon.height() <= block.box.height() * 2.6f &&
                balloon.left <= block.box.left && balloon.right >= block.box.right &&
                balloon.top <= block.box.top && balloon.bottom >= block.box.bottom)
        val narration = cls.kind == "caixa"

        val lineBoxes = block.lines.filter { it.width() > 0 && it.height() > 0 }
            .ifEmpty { listOf(block.box) }

        // Tape per original line, tight on the letters. Narration boxes get
        // each tape widened to the full inner width of the box, line by
        // line, so no English fragment survives at the edges, still never
        // leaving the box. Speech keeps the tight tape that already works.
        // Text on art gets the minimum tight tape, colored per line from
        // the background right around that line's letters.
        val lineTapes: List<Pair<RectF, Int>> = lineBoxes.map { line ->
            val color = if (reliable) {
                // The balloon fill is the light interior. Sampling the text
                // box alone could return beige artwork when the box reaches
                // past the balloon, painting a beige patch under it; take
                // the lightest proven interior candidate instead.
                listOfNotNull(
                    fireonSampleFillInside(source, block.box),
                    fireonSampleInsideBorder(source, balloon),
                    sampledBg,
                ).maxByOrNull { fireonLuminance(it) } ?: sampledBg
            } else {
                fireonSampleAroundLine(source, line)
            }
            // A little more slack than the old 2px, and when the interior
            // is proven the tape grows to the actual letter pixels of the
            // line, antialiasing included, so no English edge survives.
            // It is clipped to the interior: never outside the balloon or
            // box, never over panel, art or a face, and never exaggerated.
            val rect = fireonTapeRect(source, line, balloon, reliable, narration, oval, color)
            // Julian's direction: simple white squares over the English
            // inside the balloon, Portuguese on top, original balloon
            // preserved visible. The sampled fill above is only used to
            // find the letter pixels; the painted square is white.
            rect to if (reliable) Color.WHITE else color
        }
        val bgColor = lineTapes.first().second
        // Residual letter cleanup inside a proven balloon: any English
        // fragment the line tapes missed gets its own tight tape, still
        // inside the balloon, so no fragment survives beside the
        // Portuguese. Unproven art is never scanned this way.
        val tapes = if (reliable) {
            lineTapes + fireonResidualTapes(
                source, balloon, oval, lineTapes, bgColor, block.lineHeight,
            ).map { it to bgColor }
        } else {
            lineTapes
        }
        val tapeUnion = tapes.fold(RectF(tapes.first().first)) { acc, tape ->
            acc.union(tape.first); acc
        }
        // Rigid containment. The safe area is the proven interior with a
        // real inner margin, or, without a proven balloon, the tape union
        // itself. Portuguese is fitted, centered and clipped inside it:
        // never outside the tape area, never over the art, never cut by
        // or stuck to the border, and never an empty patch elsewhere.
        val margin = maxOf(5f, minOf(balloon.width(), balloon.height()) * 0.045f)
            .coerceAtMost(16f)
        val safe = if (reliable) {
            RectF(
                balloon.left + margin, balloon.top + margin,
                balloon.right - margin, balloon.bottom - margin,
            )
        } else {
            RectF(
                tapeUnion.left - 2f, tapeUnion.top - 2f,
                tapeUnion.right + 2f, tapeUnion.bottom + 2f,
            )
        }
        if (safe.isEmpty) safe.set(tapeUnion)
        val widestTape = tapes.maxOf { it.first.width() }
        val textW = minOf(
            if (narration) safe.width() else maxOf(widestTape, lineBoxes.maxOf { it.width() }.toFloat()),
            safe.width(),
        ).coerceAtLeast(12f)
        val textH = minOf(
            maxOf(block.box.height().toFloat(), tapeUnion.height()),
            safe.height(),
        ).coerceAtLeast(10f)
        // Center on the tape the English occupied, clamped into the safe
        // interior. Centering on the whole balloon while fitting to the
        // original lines pushed Portuguese off its own tape.
        val desiredCx = if (narration) safe.centerX() else tapeUnion.centerX()
        val desiredCy = tapeUnion.centerY()
        val minSize = maxOf(8f, block.lineHeight * 0.38f)
        var size = block.lineHeight.coerceIn(minSize, 90f)
        var spacing = 1.08f
        var display = text
        var lines: List<String> = listOf(display)
        var widest = 0f
        var guard = 0
        while (guard++ < 90) {
            tp.textSize = size
            lines = wrapText(display, tp, textW)
            val neededH = lines.size * size * spacing
            widest = lines.maxOfOrNull { tp.measureText(it) } ?: 0f
            if (neededH <= textH && widest <= textW) break
            val shortened = fireonShorten(display)
            when {
                widest > textW && size > minSize ->
                    size = maxOf(minSize, size * (textW / widest) * 0.98f)
                size > minSize -> size = maxOf(minSize, size - 1.5f)
                spacing > 0.9f -> spacing -= 0.04f
                shortened != display && shortened.isNotBlank() ->
                    display = shortened
                size > 5f -> size = maxOf(5f, size * 0.9f)
                else -> break
            }
        }
        tp.textSize = size
        var totalTextH = lines.size * size * spacing
        fun clampCx(x: Float): Float = x.coerceIn(
            safe.left + widest / 2f,
            maxOf(safe.left + widest / 2f, safe.right - widest / 2f),
        )
        fun clampCy(y: Float): Float = y.coerceIn(
            safe.top + totalTextH / 2f,
            maxOf(safe.top + totalTextH / 2f, safe.bottom - totalTextH / 2f),
        )
        var cx = clampCx(desiredCx)
        var cy = clampCy(desiredCy)

        // Never overlap translation letters: this plan reserves the
        // bounds its Portuguese will occupy, and if an earlier plan
        // already reserved part of that space, this one shifts inside
        // its own safe interior first, then shrinks, rewraps and
        // shortens until it fits its own space alone. Covering
        // leftover English is allowed; covering another translation
        // is not, in either direction.
        fun textBoundsAt(x: Float, y: Float): RectF = RectF(
            x - widest / 2f - 2f, y - totalTextH / 2f - 2f,
            x + widest / 2f + 2f, y + totalTextH / 2f + 2f,
        )
        fun overlapArea(bounds: RectF): Float {
            var area = 0f
            for (plan in plans) {
                val w = minOf(bounds.right, plan.textBounds.right) -
                    maxOf(bounds.left, plan.textBounds.left)
                val h = minOf(bounds.bottom, plan.textBounds.bottom) -
                    maxOf(bounds.top, plan.textBounds.top)
                if (w > 0f && h > 0f) area += w * h
            }
            return area
        }
        var attempt = 0
        while (attempt++ < 28 && overlapArea(textBoundsAt(cx, cy)) > 0f) {
            var bestX = cx
            var bestY = cy
            var bestArea = overlapArea(textBoundsAt(cx, cy))
            var bestDist = Float.MAX_VALUE
            for (fx in listOf(0.5f, 0.3f, 0.7f, 0.15f, 0.85f, 0.05f, 0.95f)) {
                for (fy in listOf(0.5f, 0.3f, 0.7f, 0.15f, 0.85f, 0.05f, 0.95f)) {
                    val candX = clampCx(safe.left + safe.width() * fx)
                    val candY = clampCy(safe.top + safe.height() * fy)
                    val area = overlapArea(textBoundsAt(candX, candY))
                    val dist = kotlin.math.abs(candX - desiredCx) +
                        kotlin.math.abs(candY - desiredCy)
                    if (area < bestArea ||
                        (area == 0f && bestArea == 0f && dist < bestDist)
                    ) {
                        bestX = candX
                        bestY = candY
                        bestArea = area
                        bestDist = dist
                    }
                }
            }
            cx = bestX
            cy = bestY
            if (bestArea == 0f) break
            val shortened = fireonShorten(display)
            when {
                size > 7f -> size = maxOf(6f, size * 0.85f)
                shortened != display && shortened.isNotBlank() ->
                    display = shortened
                size > 4f -> size = maxOf(4f, size * 0.85f)
                else -> break
            }
            tp.textSize = size
            lines = wrapText(display, tp, textW)
            widest = lines.maxOfOrNull { tp.measureText(it) } ?: 0f
            totalTextH = lines.size * size * spacing
            cx = clampCx(cx)
            cy = clampCy(cy)
        }
        val textBounds = textBoundsAt(cx, cy)

        val luminance = (0.299 * Color.red(bgColor) + 0.587 * Color.green(bgColor) +
            0.114 * Color.blue(bgColor)) / 255.0
        val textColor = if (luminance < 0.45) Color.WHITE else Color.BLACK

        // Tapes and Portuguese share one rigid clip: the safe
        // interior with its margin. Round balloons keep their round
        // clip; they are never turned into rectangles, and text can no
        // longer be drawn outside its tape or balloon. The plan is
        // only recorded here; painting happens in two phases in
        // fireonDrawTranslations, all tapes before all Portuguese.
        val clipPath = android.graphics.Path()
        when {
            reliable && oval ->
                clipPath.addOval(safe, android.graphics.Path.Direction.CW)
            reliable && cls.kind == "fala" -> clipPath.addRoundRect(
                safe,
                minOf(safe.width(), safe.height()) * 0.16f,
                minOf(safe.width(), safe.height()) * 0.16f,
                android.graphics.Path.Direction.CW,
            )
            else -> clipPath.addRect(safe, android.graphics.Path.Direction.CW)
        }
        plans.add(
            FireonDrawPlan(
                tapes, clipPath, lines, cx, cy, size, spacing,
                textColor, textBounds,
            ),
        )
}




/**
 * Tight tapes over residual letter pixels inside a proven balloon that
 * the per-line tapes missed: a fragment of English beside or below the
 * translated lines. Only the proven interior is scanned, inset from the
 * border, and only letter-like clusters become tape, so art, faces and
 * the panel are never covered.
 */
private fun fireonResidualTapes(
    source: Bitmap,
    balloon: RectF,
    oval: Boolean,
    existing: List<Pair<RectF, Int>>,
    fill: Int,
    lineHeight: Float,
): List<RectF> {
    val inset = maxOf(3f, minOf(balloon.width(), balloon.height()) * 0.025f)
    val interior = RectF(
        balloon.left + inset, balloon.top + inset,
        balloon.right - inset, balloon.bottom - inset,
    )
    if (interior.isEmpty) return emptyList()
    val left = interior.left.toInt().coerceAtLeast(0)
    val right = interior.right.toInt().coerceAtMost(source.width - 1)
    val top = interior.top.toInt().coerceAtLeast(0)
    val bottom = interior.bottom.toInt().coerceAtMost(source.height - 1)
    if (right <= left || bottom <= top) return emptyList()
    val rows = bottom - top + 1
    val rowCount = IntArray(rows)
    val rowMinX = IntArray(rows) { Int.MAX_VALUE }
    val rowMaxX = IntArray(rows) { Int.MIN_VALUE }
    val fillLum = fireonLuminance(fill)
    val icx = interior.centerX()
    val icy = interior.centerY()
    val irx = (interior.width() / 2f).coerceAtLeast(1f)
    val iry = (interior.height() / 2f).coerceAtLeast(1f)
    for (y in top..bottom) {
        for (x in left..right) {
            if (oval) {
                val nx = (x - icx) / irx
                val ny = (y - icy) / iry
                if (nx * nx + ny * ny > 1f) continue
            }
            if (existing.any { x >= it.first.left && x <= it.first.right &&
                    y >= it.first.top && y <= it.first.bottom }
            ) {
                continue
            }
            val pxLum = fireonLuminance(source.getPixel(x, y))
            val letterLike = if (fillLum >= 128) {
                pxLum < fillLum - 65
            } else {
                pxLum > fillLum + 65
            }
            if (letterLike) {
                val row = y - top
                rowCount[row]++
                if (x < rowMinX[row]) rowMinX[row] = x
                if (x > rowMaxX[row]) rowMaxX[row] = x
            }
        }
    }
    val result = mutableListOf<RectF>()
    var row = 0
    while (row < rows) {
        if (rowCount[row] < 2) {
            row++
            continue
        }
        var end = row
        var gap = 0
        var scan = row + 1
        while (scan < rows && gap <= 3) {
            if (rowCount[scan] >= 2) {
                end = scan
                gap = 0
            } else {
                gap++
            }
            scan++
        }
        var count = 0
        var minX = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        for (r in row..end) {
            count += rowCount[r]
            if (rowMinX[r] < minX) minX = rowMinX[r]
            if (rowMaxX[r] > maxX) maxX = rowMaxX[r]
        }
        val bandH = (end - row + 1).toFloat()
        val bandW = if (maxX >= minX) (maxX - minX + 1).toFloat() else 0f
        val density = if (bandW > 0f) count / (bandW * bandH) else 0f
        val borderBand = bandW > interior.width() * 0.9f &&
            bandH < lineHeight * 0.45f
        if (bandH >= 3f && bandH <= lineHeight * 2.2f && bandW >= 4f &&
            density >= 0.025f && !borderBand
        ) {
            val rect = RectF(
                minX - 2f, top + row - 2f,
                maxX + 3f, top + end + 3f,
            )
            if (rect.intersect(interior)) result.add(rect)
        }
        row = end + 1
    }
    return result
}

/**
 * Tape rectangle for one original line. Starts from the line box with a
 * modest slack, then, when the balloon or box interior is proven, expands
 * to cover every pixel that contrasts with the fill around that line: the
 * letters themselves, including antialiased edges the tight OCR box can
 * miss. The result is intersected with the interior, inset from the border,
 * so it can never leave the balloon or box or cover panel, art or a face.
 */
private fun fireonTapeRect(
    source: Bitmap,
    line: Rect,
    balloon: RectF,
    reliable: Boolean,
    narration: Boolean,
    oval: Boolean,
    fill: Int,
): RectF {
    val h = line.height().toFloat().coerceAtLeast(1f)
    val padX = (h * 0.22f).coerceIn(3f, 16f)
    val padY = (h * 0.26f).coerceIn(3f, 16f)
    // Tight square on the line's letters for speech and narration
    // alike: never widened to the full box width, so the original
    // balloon or box stays visible around the white square.
    val rect = RectF(
        line.left - padX, line.top - padY, line.right + padX, line.bottom + padY,
    )
    if (!reliable) {
        // Even without a proven interior, tape never spills past sane
        // balloon bounds that contain the line: that spill was the beige
        // patch left hanging under the last balloon of a chain.
        val sane = balloon.width() <= line.width() * 2.6f + 40f &&
            balloon.height() <= line.height() * 6f + 40f &&
            balloon.left <= line.left && balloon.right >= line.right &&
            balloon.top <= line.top && balloon.bottom >= line.bottom
        if (sane) {
            val contained = RectF(rect)
            if (contained.intersect(
                    RectF(balloon.left + 2f, balloon.top + 2f, balloon.right - 2f, balloon.bottom - 2f),
                )
            ) {
                return contained
            }
        }
        return rect
    }

    val inset = maxOf(2.5f, minOf(balloon.width(), balloon.height()) * 0.02f)
    val interior = RectF(
        balloon.left + inset, balloon.top + inset,
        balloon.right - inset, balloon.bottom - inset,
    )
    if (interior.isEmpty) return rect

    // Search just around the line for letter pixels: anything that
    // contrasts with the fill, light antialiasing included.
    // Search band hugs the line itself. A taller band reached artwork
    // below the balloon and stretched the tape into a patch under it.
    // Wide enough along the line to reach a word fragment the OCR box
    // cut off, still only within this line band and the proven interior.
    val search = RectF(
        line.left - maxOf(24f, h * 2.2f), line.top - maxOf(7f, h * 0.6f),
        line.right + maxOf(24f, h * 2.2f), line.bottom + maxOf(7f, h * 0.6f),
    )
    if (!search.intersect(interior)) return rect
    val fr = Color.red(fill)
    val fg = Color.green(fill)
    val fb = Color.blue(fill)
    var minX = Int.MAX_VALUE
    var minY = Int.MAX_VALUE
    var maxX = Int.MIN_VALUE
    var maxY = Int.MIN_VALUE
    var y = search.top.toInt().coerceAtLeast(0)
    val yEnd = search.bottom.toInt().coerceAtMost(source.height - 1)
    val xStart = search.left.toInt().coerceAtLeast(0)
    val xEnd = search.right.toInt().coerceAtMost(source.width - 1)
    val icx = interior.centerX()
    val icy = interior.centerY()
    val irx = (interior.width() / 2f).coerceAtLeast(1f)
    val iry = (interior.height() / 2f).coerceAtLeast(1f)
    while (y <= yEnd) {
        var x = xStart
        while (x <= xEnd) {
            // Round balloon: only pixels inside the oval count, so art in
            // the corners never stretches the tape.
            if (oval) {
                val nx = (x - icx) / irx
                val ny = (y - icy) / iry
                if (nx * nx + ny * ny > 1f) {
                    x++
                    continue
                }
            }
            val px = source.getPixel(x, y)
            val dr = Color.red(px) - fr
            val dg = Color.green(px) - fg
            val db = Color.blue(px) - fb
            // Letter pixels only: dark letters on light fill, or light
            // letters on dark fill. Mere contrast also matched beige
            // artwork and stretched the tape over it.
            val fillLum = fireonLuminance(fill)
            val pxLum = fireonLuminance(px)
            val letterLike = if (fillLum >= 128) pxLum < fillLum - 42 else pxLum > fillLum + 42
            if (letterLike && dr * dr + dg * dg + db * db > 42 * 42) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
            x++
        }
        y++
    }
    if (minX != Int.MAX_VALUE) {
        // Cover the real letter edges, clamped to the line band so the
        // tape cannot grow a tail below or beside the balloon.
        rect.union(
            RectF(
                maxOf(minX - 2f, line.left - maxOf(20f, h * 2f)),
                maxOf(minY - 2f, line.top - h * 0.65f),
                minOf(maxX + 3f, line.right + maxOf(20f, h * 2f)),
                minOf(maxY + 3f, line.bottom + h * 0.65f),
            ),
        )
    }
    // Hard limit: inside the balloon or box, always.
    if (!rect.intersect(interior)) return RectF(line)
    return rect
}

/**
 * Own closed border bounds of one block: narration box first, then the
 * traced balloon circuit. Null when no border can be proven.
 */
private fun fireonOwnBounds(bitmap: Bitmap, block: FireonBlock): RectF? =
    fireonDetectNarrationBox(bitmap, block)
        ?: fireonTraceBorder(bitmap, block.box).first

private fun fireonLuminance(color: Int): Double =
    0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)

/**
 * Narration box recognition by its straight closed border. Scanning
 * outward from the text, the first strong straight dark line on each side
 * is the box border: a narration border covers the whole text width or
 * height at one exact row or column, while a round balloon arc covers only
 * a short span at any given row or column. This catches thin borders and
 * colored borders that the ray tracing steps over, and small text, because
 * it looks for a line, not for a shape score. Three proven straight sides
 * are enough: the fourth side is often the panel edge itself when the box
 * hugs the panel, and is inferred from the opposite padding. Padding must
 * hug the text, as narration text fills its box; a panel rectangle far
 * around a speech balloon is rejected by that padding limit.
 */
/** Dark or strongly colored border ink, including thin red box borders. */
private fun fireonIsBorderPixel(color: Int): Boolean {
    val r = Color.red(color)
    val g = Color.green(color)
    val b = Color.blue(color)
    val lum = fireonLuminance(color)
    val spread = maxOf(r, g, b) - minOf(r, g, b)
    return lum < 165 || (spread > 55 && lum < 225)
}

private fun fireonDetectNarrationBox(bitmap: Bitmap, block: FireonBlock): RectF? {
    val box = block.box
    if (box.width() < 24 || box.height() < 12) return null
    val maxPadX = maxOf(38f, box.width() * 0.45f)
    val maxPadY = maxOf(38f, block.lineHeight * 1.9f)

    fun horizontalCoverage(y: Int): Float {
        if (y !in 0 until bitmap.height) return 0f
        var dark = 0
        var total = 0
        var x = (box.left + 2).coerceAtLeast(0)
        val xEnd = (box.right - 2).coerceAtMost(bitmap.width - 1)
        while (x <= xEnd) {
            total++
            if (fireonIsBorderPixel(bitmap.getPixel(x, y))) dark++
            x += 2
        }
        return if (total == 0) 0f else dark.toFloat() / total
    }
    fun verticalCoverage(x: Int): Float {
        if (x !in 0 until bitmap.width) return 0f
        var dark = 0
        var total = 0
        var y = (box.top + 2).coerceAtLeast(0)
        val yEnd = (box.bottom - 2).coerceAtMost(bitmap.height - 1)
        while (y <= yEnd) {
            total++
            if (fireonIsBorderPixel(bitmap.getPixel(x, y))) dark++
            y += 2
        }
        return if (total == 0) 0f else dark.toFloat() / total
    }

    var top: Int? = null
    var y = box.top - 2
    while (y >= box.top - maxPadY && y >= 0) {
        if (horizontalCoverage(y) >= 0.58f) { top = y; break }
        y--
    }
    var bottom: Int? = null
    y = box.bottom + 2
    while (y <= box.bottom + maxPadY && y < bitmap.height) {
        if (horizontalCoverage(y) >= 0.58f) { bottom = y; break }
        y++
    }
    var left: Int? = null
    var x = box.left - 2
    while (x >= box.left - maxPadX && x >= 0) {
        if (verticalCoverage(x) >= 0.58f) { left = x; break }
        x--
    }
    var right: Int? = null
    x = box.right + 2
    while (x <= box.right + maxPadX && x < bitmap.width) {
        if (verticalCoverage(x) >= 0.58f) { right = x; break }
        x++
    }

    val sides = listOf(top, bottom, left, right).count { it != null }
    if (sides < 3) return null

    // Interior just inside a proven border must be the box fill, mostly
    // light, not artwork: this rejects panel borders around speech.
    fun interiorLightHorizontal(borderY: Int, inward: Int): Boolean {
        val yy = borderY + inward * 4
        if (yy !in 0 until bitmap.height) return false
        var light = 0
        var total = 0
        var xx = (box.left + 2).coerceAtLeast(0)
        val xEnd = (box.right - 2).coerceAtMost(bitmap.width - 1)
        while (xx <= xEnd) {
            total++
            if (fireonLuminance(bitmap.getPixel(xx, yy)) > 150) light++
            xx += 3
        }
        return total > 0 && light.toFloat() / total >= 0.62f
    }
    fun interiorLightVertical(borderX: Int, inward: Int): Boolean {
        val xx = borderX + inward * 4
        if (xx !in 0 until bitmap.width) return false
        var light = 0
        var total = 0
        var yy = (box.top + 2).coerceAtLeast(0)
        val yEnd = (box.bottom - 2).coerceAtMost(bitmap.height - 1)
        while (yy <= yEnd) {
            total++
            if (fireonLuminance(bitmap.getPixel(xx, yy)) > 150) light++
            yy += 3
        }
        return total > 0 && light.toFloat() / total >= 0.62f
    }
    val interiorChecks = listOfNotNull(
        top?.let { interiorLightHorizontal(it, 1) },
        bottom?.let { interiorLightHorizontal(it, -1) },
        left?.let { interiorLightVertical(it, 1) },
        right?.let { interiorLightVertical(it, -1) },
    )
    if (interiorChecks.count { it } < 2) return null

    val padTop = top?.let { box.top - it }
    val padBottom = bottom?.let { it - box.bottom }
    val padLeft = left?.let { box.left - it }
    val padRight = right?.let { it - box.right }
    val bounds = RectF(
        (left ?: (box.left - (padRight ?: 8))).toFloat(),
        (top ?: (box.top - (padBottom ?: 8))).toFloat(),
        (right ?: (box.right + (padLeft ?: 8))).toFloat(),
        (bottom ?: (box.bottom + (padTop ?: 8))).toFloat(),
    )
    if (bounds.width() < box.width() || bounds.height() < box.height()) return null
    if (bounds.width() > box.width() * 2.05f) return null
    if (bounds.height() > box.height() + block.lineHeight * 4f) return null
    // Square corners are what separate a narration box from a speech
    // balloon with rounded corners: both have straight sides, but only
    // the box has its border lines meeting dark at the corner point.
    // A rounded balloon corner is empty there. Without this test almost
    // every speech balloon was classified as a narration box.
    fun darkAt(x: Int, y: Int): Boolean =
        x in 0 until bitmap.width && y in 0 until bitmap.height &&
            fireonIsBorderPixel(bitmap.getPixel(x, y))
    fun squareCorner(cx: Int, cy: Int, dx: Int, dy: Int): Boolean {
        val reach = minOf(12, maxOf(6, (bounds.width() / 6f).toInt()))
        var horizontal = false
        var vertical = false
        for (off in -1..3) {
            var dark = 0
            var total = 0
            for (i in 0..reach) {
                total++
                if (darkAt(cx + dx * i, cy + dy * off)) dark++
            }
            if (total > 0 && dark.toFloat() / total >= 0.65f) horizontal = true
            dark = 0
            total = 0
            for (i in 0..reach) {
                total++
                if (darkAt(cx + dx * off, cy + dy * i)) dark++
            }
            if (total > 0 && dark.toFloat() / total >= 0.65f) vertical = true
        }
        return horizontal && vertical && (darkAt(cx, cy) || darkAt(cx + dx, cy + dy))
    }
    val corners = listOf(
        squareCorner(bounds.left.toInt(), bounds.top.toInt(), 1, 1),
        squareCorner(bounds.right.toInt(), bounds.top.toInt(), -1, 1),
        squareCorner(bounds.left.toInt(), bounds.bottom.toInt(), 1, -1),
        squareCorner(bounds.right.toInt(), bounds.bottom.toInt(), -1, -1),
    )
    val neededCorners = 2
    if (corners.count { it } < neededCorners) return null
    return bounds
}

/**
 * Lettering, logos and big sound effects are not speech. They read as very
 * large letters, usually one short shout, with no closed balloon border
 * around them. Those stay original; translating them paints giant text
 * over the art.
 */
private fun fireonIsLettering(bitmap: Bitmap, block: FireonBlock): Boolean =
    fireonClassify(bitmap, block).kind == "letreiro"

/** One classification used by drawing, inspection and verification. */
private data class FireonClassification(
    val kind: String,
    val bounds: RectF?,
    val oval: Boolean,
)

/**
 * Fala: a closed curved or rounded border circuit around the letters.
 * Caixa: a straight border with square corners, proven by the narration
 * detector including its corner test. Arte: no closed border at all.
 * Letreiro: credits, sign, title, logo or sound effect, which stay
 * original and are never forced or marked as failed. The same signals
 * everywhere keep visually identical balloons classified identically.
 */
/** Fraction of a bounds perimeter carrying dark or colored border ink. */
private fun fireonPerimeterBorderFraction(bitmap: Bitmap, bounds: RectF): Float {
    var border = 0
    var total = 0
    val left = bounds.left.toInt()
    val right = bounds.right.toInt()
    val top = bounds.top.toInt()
    val bottom = bounds.bottom.toInt()
    var x = left
    while (x <= right) {
        for (y in intArrayOf(top, bottom)) {
            if (x in 0 until bitmap.width && y in 0 until bitmap.height) {
                total++
                if (fireonIsBorderPixel(bitmap.getPixel(x, y))) border++
            }
        }
        x += 3
    }
    var y = top
    while (y <= bottom) {
        for (xx in intArrayOf(left, right)) {
            if (xx in 0 until bitmap.width && y in 0 until bitmap.height) {
                total++
                if (fireonIsBorderPixel(bitmap.getPixel(xx, y))) border++
            }
        }
        y += 3
    }
    return if (total == 0) 0f else border.toFloat() / total
}

private val fireonClassifyCache =
    java.util.Collections.synchronizedMap(
        java.util.WeakHashMap<FireonBlock, Pair<Int, FireonClassification>>(),
    )

private fun fireonClassify(bitmap: Bitmap, block: FireonBlock): FireonClassification {
    val bitmapKey = System.identityHashCode(bitmap) * 31 +
        bitmap.width * 7 + bitmap.height
    fireonClassifyCache[block]?.let { (key, cached) ->
        if (key == bitmapKey) return cached
    }
    val result = fireonClassifyUncached(bitmap, block)
    fireonClassifyCache[block] = bitmapKey to result
    return result
}

private fun fireonClassifyUncached(
    bitmap: Bitmap,
    block: FireonBlock,
): FireonClassification {
    val pageW = bitmap.width.toFloat().coerceAtLeast(1f)
    val text = block.text.trim()
    val lower = text.lowercase()
    val words = lower.split(Regex("[^\\p{L}]+")).filter { it.isNotEmpty() }
    // Credits are lettering even inside a rectangle.
    val creditPattern = Regex(
        "(\\b(editor|writer|artist|letterer|colorist|colourist|penciler|" +
            "penciller|inker|cover)\\s*:)|" +
            "(\\b(written|art|story|script|drawn|colors|colours|letters|cover) by\\b)|" +
            "(editor-in-chief|assistant editor|variant cover|all rights reserved|" +
            "published by|copyright|special thanks|created by)",
    )
    if (creditPattern.containsMatchIn(lower)) {
        return FireonClassification("letreiro", null, false)
    }
    // Page footer with a site address is lettering, never speech, so
    // the arte verification below can safely force real small speech.
    if (lower.contains("readcomic") || lower.contains("free comics") ||
        lower.contains("read more") ||
        Regex("\\b[\\p{L}0-9-]+\\.(com|to|net|org)\\b").containsMatchIn(lower)
    ) {
        return FireonClassification("letreiro", null, false)
    }
    // Title-sized letters are lettering only when no closed balloon
    // border proves them speech: a stylized shout balloon like THIS
    // IS SO FUN has huge letters inside an irregular closed border
    // and is fala, while a title in a straight rectangle and a bare
    // sound effect like WHMMP have no such circuit and stay original.
    val titleSized = block.lineHeight > pageW * 0.065f && words.size <= 8
    // A short sound inside a balloon or box is still lettering: it stays
    // original and is never forced or marked failed for its size.
    val earlySoundWords = setOf(
        "boom", "bam", "pow", "wham", "thoom", "krakoom", "argh", "ugh",
        "oof", "thud", "crash", "smash", "bang", "whoosh", "splash",
        "click", "clack", "buzz", "beep", "honk", "screech", "roar",
        "growl", "hiss", "pop", "snap", "crack", "thwip", "bwip",
        "shunk", "klang", "clang", "drip", "gasp", "hnngh", "whmmp",
        "clink", "snrrt", "haha", "hahaha",
    )
    if (words.size in 1..2 && words.all { w ->
            w in earlySoundWords ||
                (w.length >= 4 &&
                    w.count { it in "aeiou" }.toFloat() / w.length <= 0.22f) ||
                Regex("(.)\\1\\1").containsMatchIn(w)
        }
    ) {
        return FireonClassification("letreiro", null, false)
    }
    val narrationBounds = fireonDetectNarrationBox(bitmap, block)
    if (narrationBounds != null && !titleSized) {
        return FireonClassification("caixa", narrationBounds, false)
    }
    val (traced, residuals) = fireonTraceBorder(bitmap, block.box)
    if (traced != null &&
        traced.width() <= block.box.width() * 2.7f + 40f &&
        traced.height() <= block.box.height() * 3.1f + 40f &&
        traced.left <= block.box.left + 10 && traced.right >= block.box.right - 10 &&
        traced.top <= block.box.top + 10 && traced.bottom >= block.box.bottom - 10
    ) {
        val (ovalRes, squareRes, _) = residuals
        // Title-sized letters inside a straight narration rectangle
        // are a title, not a stylized balloon: the traced circuit
        // fits the square model almost exactly there. An irregular
        // or curved circuit is a shout balloon and translates whole.
        if (titleSized && narrationBounds != null && squareRes < 0.07f) {
            return FireonClassification("letreiro", null, false)
        }
        val oval = squareRes - ovalRes > 0.03f
        return FireonClassification("fala", traced, oval)
    }
    if (titleSized) {
        return FireonClassification("letreiro", null, false)
    }
    if (narrationBounds != null) {
        return FireonClassification("caixa", narrationBounds, false)
    }
    // Closed-circuit fallback: colour expansion stopped by a dark circuit
    // around light fill is a balloon even when ray tracing missed a thin
    // or broken border. Arte is only what has no closed border at all.
    val sampled = fireonSampleBackground(bitmap, block.box)
    val (expanded, expandedOval) = fireonDetectBalloon(bitmap, block.box, sampled)
    if (expanded.width() <= block.box.width() * 2.4f + 36f &&
        expanded.height() <= block.box.height() * 2.9f + 36f &&
        expanded.left <= block.box.left + 6 &&
        expanded.right >= block.box.right - 6 &&
        expanded.top <= block.box.top + 6 &&
        expanded.bottom >= block.box.bottom - 6 &&
        fireonPerimeterBorderFraction(bitmap, expanded) >= 0.42f &&
        fireonLightFraction(
            bitmap, sampled,
            expanded.left.toInt() + 4, expanded.top.toInt() + 4,
            expanded.right.toInt() - 4, expanded.bottom.toInt() - 4,
        ) >= 0.55f
    ) {
        return FireonClassification("fala", expanded, expandedOval)
    }
    // No closed border from here on: lettering or plain art text.
    val hugeLetters = block.lineHeight > pageW * 0.045f && words.size <= 7
    val signLike = text.contains("&") && words.size <= 5 &&
        block.lineHeight > pageW * 0.03f
    val soundWords = setOf(
        "boom", "bam", "pow", "wham", "thoom", "krakoom", "argh", "ugh",
        "oof", "thud", "crash", "smash", "bang", "whoosh", "splash",
        "click", "clack", "buzz", "beep", "honk", "screech", "roar",
        "growl", "hiss", "pop", "snap", "crack", "thwip", "bwip",
        "shunk", "klang", "clang", "drip", "gasp", "hnngh", "whmmp",
    )
    val onomatopoeia = words.size in 1..2 && words.all { w ->
        w in soundWords ||
            (w.length >= 4 && w.count { it in "aeiou" }.toFloat() / w.length <= 0.25f) ||
            Regex("(.)\\1\\1").containsMatchIn(w)
    }
    if (hugeLetters || signLike || onomatopoeia) {
        return FireonClassification("letreiro", null, false)
    }
    return FireonClassification("arte", null, false)
}

/**
 * Background color right around one line of letters, for text printed
 * straight on the art with no balloon: sample the ring just outside the
 * line box and take the median, so the tight tape blends with the local
 * art instead of becoming a visible block of another color.
 */
private fun fireonSampleAroundLine(bitmap: Bitmap, line: Rect): Int {
    val samples = mutableListOf<Int>()
    val padX = maxOf(3, (line.width() * 0.06f).toInt())
    val padY = maxOf(3, (line.height() * 0.35f).toInt())
    var y = (line.top - padY).coerceAtLeast(0)
    val yEnd = (line.bottom + padY).coerceAtMost(bitmap.height - 1)
    while (y <= yEnd) {
        var x = (line.left - padX).coerceAtLeast(0)
        val xEnd = (line.right + padX).coerceAtMost(bitmap.width - 1)
        while (x <= xEnd) {
            val insideLetters = x in line.left..line.right && y in line.top..line.bottom
            if (!insideLetters) samples.add(bitmap.getPixel(x, y))
            x += 3
        }
        y += 3
    }
    if (samples.isEmpty()) return Color.WHITE
    val r = samples.map { Color.red(it) }.sorted()[samples.size / 2]
    val g = samples.map { Color.green(it) }.sorted()[samples.size / 2]
    val b = samples.map { Color.blue(it) }.sorted()[samples.size / 2]
    return Color.rgb(r, g, b)
}

/**
 * Last resort when even the minimum font does not fit the original space:
 * shorten the translation itself, dropping filler words first and then
 * trailing words, instead of deforming the balloon.
 */
private fun fireonShorten(text: String): String {
    val filler = setOf(
        "muito", "muita", "bem", "já", "então", "realmente", "simplesmente",
        "apenas", "só", "também", "ainda", "mesmo", "próprio", "própria",
    )
    val words = text.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val withoutFiller = words.filter {
        it.lowercase().trim('.', ',', '!', '?', '…') !in filler
    }
    val kept = if (withoutFiller.size < words.size && withoutFiller.size >= 3) {
        withoutFiller
    } else {
        words.dropLast(1)
    }
    return kept.joinToString(" ").trim().ifBlank { text }
}

/** Median color inside the text box: the balloon fill, letters aside. */
private fun fireonSampleFillInside(bitmap: Bitmap, box: Rect): Int? {
    val samples = mutableListOf<Int>()
    val stepX = maxOf(2, box.width() / 24)
    val stepY = maxOf(2, box.height() / 24)
    var y = box.top.coerceAtLeast(0)
    val yEnd = box.bottom.coerceAtMost(bitmap.height - 1)
    val xStart = box.left.coerceAtLeast(0)
    val xEnd = box.right.coerceAtMost(bitmap.width - 1)
    while (y <= yEnd) {
        var x = xStart
        while (x <= xEnd) {
            samples.add(bitmap.getPixel(x, y))
            x += stepX
        }
        y += stepY
    }
    if (samples.isEmpty()) return null
    val r = samples.map { Color.red(it) }.sorted()[samples.size / 2]
    val g = samples.map { Color.green(it) }.sorted()[samples.size / 2]
    val b = samples.map { Color.blue(it) }.sorted()[samples.size / 2]
    return Color.rgb(r, g, b)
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
        // Start just outside the letters. Starting farther out jumped
        // over the border whenever the text nearly filled its balloon,
        // which is exactly the common case, and the balloon read as arte.
        val startR = minOf(
            if (kotlin.math.abs(dx) > 0.01f) (textBox.width() / 2f + 1.5f) / kotlin.math.abs(dx) else Float.MAX_VALUE,
            if (kotlin.math.abs(dy) > 0.01f) (textBox.height() / 2f + 1.5f) / kotlin.math.abs(dy) else Float.MAX_VALUE,
        )
        var darkRun = 0
        var r = startR
        while (r <= maxR) {
            val x = (cx + dx * r).toInt()
            val y = (cy + dy * r).toInt()
            if (x !in 0 until bitmap.width || y !in 0 until bitmap.height) break
            val c = bitmap.getPixel(x, y)
            if (fireonIsBorderPixel(c)) {
                darkRun++
                if (darkRun >= 2) {
                    points.add(cx + dx * (r - 1.5f) to cy + dy * (r - 1.5f))
                    break
                }
            } else {
                darkRun = 0
            }
            r += 1.2f
        }
    }
    if (points.size < 12) return null to Triple(1f, 1f, points.size)
    // Bounds from near-extreme percentiles so tail rays and artwork hits
    // do not stretch it, then expanded to contain the letters: percentile
    // bounds of an oval shrink inside the text box and used to reject
    // real balloons as arte.
    val xs = points.map { it.first }.sorted()
    val ys = points.map { it.second }.sorted()
    fun pct(list: List<Float>, f: Float) = list[(list.size * f).toInt().coerceIn(0, list.size - 1)]
    val bounds = RectF(pct(xs, 0.015f), pct(ys, 0.015f), pct(xs, 0.985f), pct(ys, 0.985f))
    if (bounds.width() < textBox.width() * 0.72f ||
        bounds.height() < textBox.height() * 0.72f
    ) {
        return null to Triple(1f, 1f, points.size)
    }
    val expandX = maxOf(14f, textBox.width() * 0.16f)
    val expandY = maxOf(14f, textBox.height() * 0.22f)
    if (bounds.left > textBox.left - 3 && bounds.left - (textBox.left - 3) <= expandX) {
        bounds.left = textBox.left - 3f
    }
    if (bounds.right < textBox.right + 3 && (textBox.right + 3) - bounds.right <= expandX) {
        bounds.right = textBox.right + 3f
    }
    if (bounds.top > textBox.top - 3 && bounds.top - (textBox.top - 3) <= expandY) {
        bounds.top = textBox.top - 3f
    }
    if (bounds.bottom < textBox.bottom + 3 && (textBox.bottom + 3) - bounds.bottom <= expandY) {
        bounds.bottom = textBox.bottom + 3f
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
    if (used < 10) return null to Triple(1f, 1f, used)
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

// Balloon geometry detection: original limits only, no shape is redrawn.
