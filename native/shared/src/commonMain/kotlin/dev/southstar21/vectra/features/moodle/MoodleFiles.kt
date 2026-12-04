// kotlinx.coroutines.IO is needed by the iOS compile (Dispatchers.IO is internal there without it); the Android
// analysis detekt runs sees it as unused.
@file:Suppress("UnusedImport")

package dev.southstar21.vectra.features.moodle

import dev.southstar21.vectra.core.auth.SessionListener
import dev.southstar21.vectra.core.platform.Launcher
import dev.southstar21.vectra.core.vault.Links
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/** What opening a Moodle file came to. */
internal enum class FileOpen {
    /** Handed to the phone (its app, the choice of apps, or the system viewer). */
    Opened,

    /** Downloaded, but nothing on the phone opens this kind of file. */
    NoApp,
}

/**
 * Moodle's files opened in the phone's own apps instead of the browser: downloaded with this
 * device's Moodle key into a private cache, then handed over. A file opened before opens again
 * from the cache while it is unchanged on Moodle (a changed file has a new link). The cache goes
 * when Moodle is unlinked or the account signs out.
 */
internal class MoodleFiles(private val api: MoodleApi, private val links: Links, private val launcher: Launcher) : SessionListener {
    /** Whether this device can open files itself; otherwise their Moodle page opens in the browser. */
    val available: Boolean get() = launcher.fileCacheDir() != null

    /** Whether [m] is a single file Vectra can download and open. */
    fun canOpen(m: MoodleMaterial): Boolean = available && m.kind == "resource" && m.fileUrl.isNotEmpty()

    /**
     * Downloads [m] (reporting the share done, null while the size is unknown) and opens it.
     * Throws [MoodleException] when Moodle won't hand it over.
     */
    suspend fun open(m: MoodleMaterial, onProgress: (Float?) -> Unit): FileOpen {
        val dir = launcher.fileCacheDir() ?: return FileOpen.NoApp
        val folder = Path(dir, cacheKey(m))
        val target = Path(folder, safeFileName(m))
        withContext(Dispatchers.IO) {
            if (!isComplete(target, m)) {
                val link = links.moodle() ?: throw MoodleException("nolink", "Moodle isn't linked on this device.")
                SystemFileSystem.createDirectories(folder)
                api.downloadTo(link.site, m.fileUrl, link.token, target, MaxOpenBytes) { done, size ->
                    val total = size ?: m.fileSize.takeIf { it > 0 }
                    onProgress(total?.let { (done.toFloat() / it).coerceIn(0f, 1f) })
                }
            }
        }
        val opened = withContext(Dispatchers.Main) { launcher.openFile(target.toString(), m.mimeType) }
        return if (opened) FileOpen.Opened else FileOpen.NoApp
    }

    /** Removes every downloaded file. */
    suspend fun clear() = withContext(Dispatchers.IO) {
        val dir = launcher.fileCacheDir() ?: return@withContext
        runCatching { deleteTree(Path(dir)) }
        Unit
    }

    override suspend fun onSessionCleared() = clear()

    private fun isComplete(path: Path, m: MoodleMaterial): Boolean {
        val size = SystemFileSystem.metadataOrNull(path)?.size ?: return false
        return size > 0 && (m.fileSize <= 0 || size == m.fileSize)
    }

    private fun deleteTree(path: Path) {
        val meta = SystemFileSystem.metadataOrNull(path) ?: return
        if (meta.isDirectory) SystemFileSystem.list(path).forEach(::deleteTree)
        SystemFileSystem.delete(path, mustExist = false)
    }

    private companion object {
        /** Bigger files (lecture recordings) open on Moodle's own page instead. */
        const val MaxOpenBytes = 300L shl 20
    }
}

/** A folder per file link: Moodle gives a changed file a new link, so an old copy is never reused for it. */
internal fun cacheKey(m: MoodleMaterial): String {
    var h = FnvOffset
    for (ch in m.fileUrl) h = (h xor ch.code.toULong()) * FnvPrime
    return h.toString(16)
}

/** The file's own name (its extension tells the phone what opens it), safe as a path. */
internal fun safeFileName(m: MoodleMaterial): String {
    val name = m.fileName.ifBlank { m.name }.replace(Regex("""[/\\:*?"<>|\u0000-\u001f]"""), "_").trim().trimStart('.').ifBlank { "file" }
    if (name.length <= MaxNameChars) return name
    // Too long: shorten the name, never the extension.
    val ext = name.substringAfterLast('.', "").takeIf { it.length in 1..MaxExtensionChars }?.let { ".$it" }.orEmpty()
    return name.take(MaxNameChars - ext.length) + ext
}

private const val FnvOffset = 0xcbf29ce484222325uL
private const val FnvPrime = 0x100000001b3uL
private const val MaxNameChars = 120
private const val MaxExtensionChars = 8
