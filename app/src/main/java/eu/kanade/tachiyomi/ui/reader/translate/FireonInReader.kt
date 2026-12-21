package eu.kanade.tachiyomi.ui.reader.translate

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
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
 *
 * A page that is not translated yet is never a black screen: the holder
 * first gets the loading version of the page, same art with loading dots
 * inside each balloon in the balloon's own shape, while translation runs
 * in the background. When it finishes, [onReady] refreshes the reader in
 * place and the loading balloons are replaced by the Portuguese text.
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

/** Background translations, keyed by page identity, with ready callbacks. */
private val fireonScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val fireonJobs = mutableMapOf<String, MutableList<() -> Unit>>()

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

private suspend fun fireonEnsureOriginal(context: Context, page: ReaderPage): File? {
    val originalStream = page.stream ?: return null
    return withContext(Dispatchers.IO) {
        val original = fireonOriginalFile(context, page)
        if (!original.exists() || original.length() == 0L) {
            originalStream().use { input ->
                original.outputStream().use { input.copyTo(it) }
            }
        }
        original.takeIf { it.length() > 0L }
    }
}

/**
 * Start translating [original] in the background unless already running.
 * Returns true when a job was already running; either way [onReady] is
 * called on the main thread when the translated page is ready.
 */
private fun fireonStartTranslation(
    context: Context,
    identity: String,
    original: File,
    onReady: () -> Unit,
): Boolean {
    synchronized(fireonJobs) {
        fireonJobs[identity]?.let {
            it.add(onReady)
            return true
        }
        fireonJobs[identity] = mutableListOf(onReady)
    }
    val appContext = context.applicationContext
    fireonScope.launch {
        var success = false
        try {
            fireonTranslatePage(appContext, original.absolutePath)
            success = fireonTranslatedCacheFile(appContext, original.absolutePath)
                .let { it.exists() && it.length() > 0L }
        } catch (e: Throwable) {
            val now = System.currentTimeMillis()
            val last = synchronized(fireonFailedPages) { fireonFailedPages[identity] ?: 0L }
            if (now - last > 60_000L) {
                synchronized(fireonFailedPages) { fireonFailedPages[identity] = now }
                fireonToast(appContext, "Tradutor: ${e.message ?: e.toString()}")
            }
        }
        val callbacks = synchronized(fireonJobs) { fireonJobs.remove(identity) }.orEmpty()
        if (success) {
            Handler(Looper.getMainLooper()).post { callbacks.forEach { it() } }
        }
    }
    return false
}

/**
 * Stream factory for the page image in translation mode, or null when the
 * mode is off (the holder then uses the original stream).
 *
 * Already translated: the translated page, instantly from cache.
 * Not yet: the loading page (balloons with dots, in each balloon's shape)
 * while translation runs in the background; [onReady] then refreshes the
 * reader so the Portuguese replaces the loading balloons in place.
 * Translation failure keeps the original page and explains why, once.
 */
suspend fun fireonTranslatedStream(
    context: Context,
    page: ReaderPage,
    onReady: () -> Unit = {},
): (() -> InputStream)? {
    if (!FireonTranslationMode.enabled) return null
    if (page.stream == null) return null
    val identity = fireonPageIdentity(page)
    val original = runCatching { fireonEnsureOriginal(context, page) }.getOrNull()
        ?: return null
    val translated = fireonTranslatedCacheFile(context, original.absolutePath)
    if (translated.exists() && translated.length() > 0L) {
        return { translated.inputStream() }
    }

    val alreadyRunning = synchronized(fireonJobs) { fireonJobs.containsKey(identity) }
    if (alreadyRunning) {
        // Register for the swap, then show loading balloons meanwhile.
        fireonStartTranslation(context, identity, original, onReady)
        val loading = runCatching { fireonLoadingPage(context, original.absolutePath) }
            .getOrNull()
        if (translated.exists() && translated.length() > 0L) {
            return { translated.inputStream() }
        }
        return loading?.let { file -> ({ file.inputStream() }) }
            ?: ({ original.inputStream() })
    }

    // First visit: build the loading page (OCR only, fast), start the real
    // translation behind it, and show the page with loading balloons.
    val loading = runCatching { fireonLoadingPage(context, original.absolutePath) }
        .getOrNull()
    if (translated.exists() && translated.length() > 0L) {
        return { translated.inputStream() }
    }
    fireonStartTranslation(context, identity, original, onReady)
    return loading?.let { file -> ({ file.inputStream() }) }
        ?: ({ original.inputStream() })
}

/** Pre-translate a neighboring page so turning to it is instant. */
suspend fun fireonPretranslatePage(context: Context, page: ReaderPage) {
    if (!FireonTranslationMode.enabled) return
    if (page.stream == null) return
    runCatching {
        val original = fireonEnsureOriginal(context, page) ?: return
        val translated = fireonTranslatedCacheFile(context, original.absolutePath)
        if (translated.exists() && translated.length() > 0L) return
        fireonStartTranslation(context, fireonPageIdentity(page), original) {}
    }
}
