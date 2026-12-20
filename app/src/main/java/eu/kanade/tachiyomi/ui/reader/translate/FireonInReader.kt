package eu.kanade.tachiyomi.ui.reader.translate

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/**
 * Fireon in-reader translation mode.
 *
 * When enabled, the page holders ask [fireonTranslatedStream] for the page
 * image instead of the original stream, so the translated page is rendered
 * by the reader itself: same pager/webtoon, same zoom, same page turns.
 * Nothing opens on top of the reader.
 */
object FireonTranslationMode {
    @Volatile
    var enabled: Boolean = false

    fun toggle(): Boolean {
        enabled = !enabled
        return enabled
    }
}

private val fireonFailedPages = mutableMapOf<String, Long>()

private fun fireonPageIdentity(page: ReaderPage): String {
    val chapterId = runCatching { page.chapter.chapter.id }.getOrNull()
    return "${chapterId}_${page.index}_${page.imageUrl ?: page.url}"
}

private fun fireonOriginalFile(context: Context, page: ReaderPage): File {
    val dir = File(context.cacheDir, "fireon_translate").apply { mkdirs() }
    return File(dir, "page_${fireonPageIdentity(page).hashCode().toString(16)}.img")
}

private fun fireonToast(context: Context, message: String) {
    Handler(Looper.getMainLooper()).post {
        Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
    }
}

/**
 * Returns a stream factory for the translated page image, or null when
 * translation mode is off or translation failed (the holder then falls
 * back to the original page and the user sees why, once per page).
 * Translation itself is cached on disk per chapter and page, so repeat
 * binds and page turns back are instant.
 */
suspend fun fireonTranslatedStream(
    context: Context,
    page: ReaderPage,
): (() -> InputStream)? {
    if (!FireonTranslationMode.enabled) return null
    val originalStream = page.stream ?: return null
    val identity = fireonPageIdentity(page)
    return try {
        val translatedFile = withContext(Dispatchers.IO) {
            val original = fireonOriginalFile(context, page)
            if (!original.exists() || original.length() == 0L) {
                originalStream().use { input ->
                    original.outputStream().use { input.copyTo(it) }
                }
            }
            check(original.length() > 0L) { "arquivo da página ficou vazio" }
            fireonTranslatePage(context, original.absolutePath)
            val suffix = if (FireonTranslatorPrefs.offline(context)) "#offline" else "#online"
            fireonCacheFile(context, original.absolutePath + suffix)
        }
        if (!translatedFile.exists() || translatedFile.length() == 0L) return null
        ({ translatedFile.inputStream() })
    } catch (e: Throwable) {
        val now = System.currentTimeMillis()
        val last = fireonFailedPages[identity] ?: 0L
        if (now - last > 60_000L) {
            fireonFailedPages[identity] = now
            fireonToast(
                context,
                "Tradutor: ${e.message ?: e.toString()}",
            )
        }
        null
    }
}

/** Pre-translate a neighboring page so turning to it is instant. */
suspend fun fireonPretranslatePage(context: Context, page: ReaderPage) {
    if (!FireonTranslationMode.enabled) return
    if (page.stream == null) return
    runCatching { fireonTranslatedStream(context, page) }
}
