package com.copilot.android.agent.files

import android.content.Context
import android.net.Uri
import androidx.appsearch.app.AppSearchManager
import androidx.appsearch.app.AppSearchSession
import androidx.appsearch.app.SearchSpec
import androidx.appsearch.localstorage.LocalStorage
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.copilot.android.data.prefs.CopilotPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * On-device file retrieval (the Android equivalent of ADK's FilesRetrieval).
 *
 * The user picks a folder once via the Android folder picker (SAF); the
 * persistable URI permission is stored and every text-like file inside is
 * extracted and indexed into a local AppSearch database. The assistant can
 * then run [searchFiles] / [readIndexedFile] tools against that index.
 *
 * Indexing runs on a background coroutine and is capped ([MAX_FILES],
 * [MAX_FILE_BYTES], [MAX_CONTENT_CHARS]) so huge folders cannot stall the app.
 */
@Singleton
class FilesIndexManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: CopilotPreferences,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reindexMutex = Mutex()

    private val _isIndexing = MutableStateFlow(false)
    val isIndexing: StateFlow<Boolean> = _isIndexing.asStateFlow()

    private var session: AppSearchSession? = null

    // ------------------------------------------------------------------
    // Folder selection / lifecycle (called from Settings UI)
    // ------------------------------------------------------------------

    /** Persist the picked tree URI and kick off a full reindex. */
    fun adoptFolder(uri: Uri) {
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }.onFailure { Timber.w(it, "Could not persist folder permission") }

        val name = DocumentFile.fromTreeUri(context, uri)?.name ?: uri.lastPathSegment ?: "folder"
        scope.launch {
            preferences.setIndexedFolder(uri.toString(), name)
            reindex()
        }
    }

    suspend fun clearIndex() {
        reindexMutex.withLock {
            runCatching { openSession()?.removeDocumentsByNamespace(INDEX_NAMESPACE)?.get() }
            preferences.clearIndexedFolder()
        }
    }

    // ------------------------------------------------------------------
    // Agent-facing tools
    // ------------------------------------------------------------------

    suspend fun indexStatus(): String {
        val uri = preferences.indexedFolderUri.first()
        if (uri.isNullOrBlank()) {
            return "No folder is indexed for file search. The user can pick one in Settings → Integrations."
        }
        val name = preferences.indexedFolderName.first() ?: "folder"
        val count = preferences.indexedFileCount.first()
        val at = preferences.indexedAt.first()
        return buildString {
            append("Indexed folder: $name ($count file(s)")
            if (at > 0) append(", last indexed ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(at))}")
            append(")")
            if (_isIndexing.value) append(" — reindex currently running")
        }
    }

    suspend fun searchFiles(query: String): String {
        if (query.isBlank()) return "Missing search query."
        val appSearch = openSession() ?: return "File index is unavailable on this device."
        val uri = preferences.indexedFolderUri.first()
        if (uri.isNullOrBlank()) {
            return "No folder is indexed for file search. Ask the user to pick a folder in Settings → Integrations."
        }
        return withContext(Dispatchers.IO) {
            try {
                val spec = SearchSpec.Builder()
                    .addFilterNamespaces(INDEX_NAMESPACE)
                    .build()
                val results = appSearch.search(query.trim(), spec).get()
                val docs = results.getResults().take(MAX_SEARCH_RESULTS)
                if (docs.isEmpty()) {
                    return@withContext "No indexed files matched '$query'."
                }
                buildString {
                    append("${docs.size} match(es):\n")
                    docs.forEach { doc ->
                        val name = doc.getProperty<String>("file_name") ?: "?"
                        val path = doc.getProperty<String>("relative_path") ?: "?"
                        val content = doc.getProperty<String>("content").orEmpty()
                        append("- $name ($path)\n")
                        val snippet = content.replace(Regex("\\s+"), " ").trim()
                        append("  ${snippet.take(240)}\n")
                    }
                    append("Use readIndexedFile with the relative path to get full contents.")
                }
            } catch (e: Exception) {
                Timber.w(e, "File search failed")
                "File search failed: ${e.message}"
            }
        }
    }

    /** Reads the stored content of an indexed file by its relative path or name. */
    suspend fun readIndexedFile(relativePath: String): String {
        if (relativePath.isBlank()) return "Missing file path."
        val appSearch = openSession() ?: return "File index is unavailable on this device."
        return withContext(Dispatchers.IO) {
            try {
                val wanted = relativePath.trim().trimStart('/')
                var doc = appSearch.getById(docId(wanted)).get()
                if (doc == null) {
                    // Fall back to matching on path suffix / bare file name.
                    val spec = SearchSpec.Builder()
                        .addFilterNamespaces(INDEX_NAMESPACE)
                        .build()
                    doc = appSearch.search(wanted.substringAfterLast('/'), spec).get()
                        .getResults()
                        .firstOrNull { d ->
                            val p = d.getProperty<String>("relative_path").orEmpty()
                            val n = d.getProperty<String>("file_name").orEmpty()
                            p == wanted || p.endsWith("/$wanted") || n == wanted
                        }
                }
                if (doc == null) {
                    return@withContext "No indexed file found at '$relativePath'. Use searchFiles first."
                }
                val name = doc.getProperty<String>("file_name") ?: relativePath
                val content = doc.getProperty<String>("content").orEmpty()
                "=== $name ===\n$content"
            } catch (e: Exception) {
                Timber.w(e, "Indexed file read failed")
                "Could not read indexed file: ${e.message}"
            }
        }
    }

    // ------------------------------------------------------------------
    // Indexing
    // ------------------------------------------------------------------

    suspend fun reindex(): String = reindexMutex.withLock {
        _isIndexing.value = true
        try {
            val uriString = preferences.indexedFolderUri.first()
            if (uriString.isNullOrBlank()) {
                return@withLock "No folder selected — pick one in Settings first."
            }
            val root = DocumentFile.fromTreeUri(context, uriString.toUri())
                ?: return@withLock "The indexed folder is no longer accessible — pick it again in Settings."
            val appSearch = openSession()
                ?: return@withLock "File index is unavailable on this device."

            appSearch.removeDocumentsByNamespace(INDEX_NAMESPACE).get()

            var indexed = 0
            var skipped = 0
            val batch = mutableListOf<IndexedFileDocument>()
            walk(root, "") { file, relPath ->
                if (indexed >= MAX_FILES) return@walk false
                val text = readText(file) ?: run { skipped++; return@walk true }
                batch += IndexedFileDocument(
                    id = docId(relPath),
                    fileName = file.name ?: relPath.substringAfterLast('/'),
                    relativePath = relPath,
                    contentUri = file.uri.toString(),
                    content = text,
                )
                indexed++
                if (batch.size >= BATCH_SIZE) {
                    appSearch.indexDocuments(batch.toList()).get()
                    batch.clear()
                }
                true
            }
            if (batch.isNotEmpty()) appSearch.indexDocuments(batch.toList()).get()

            preferences.setIndexStats(indexed)
            "Indexed $indexed file(s) from '${root.name ?: "folder"}' ($skipped skipped as binary/oversized)."
        } catch (e: Exception) {
            Timber.w(e, "Reindex failed")
            "Reindex failed: ${e.message}"
        } finally {
            _isIndexing.value = false
        }
    }

    private fun walk(
        dir: DocumentFile,
        prefix: String,
        onFile: (DocumentFile, String) -> Boolean,
    ) {
        dir.listFiles().forEach { child ->
            val name = child.name ?: return@forEach
            val rel = if (prefix.isEmpty()) name else "$prefix/$name"
            if (child.isDirectory) {
                walk(child, rel, onFile)
            } else if (child.isFile) {
                if (!onFile(child, rel)) return
            }
        }
    }

    // ------------------------------------------------------------------
    // Text extraction
    // ------------------------------------------------------------------

    private fun readText(file: DocumentFile): String? {
        val name = file.name?.lowercase().orEmpty()
        val mime = file.type?.lowercase().orEmpty()
        val looksText = TEXT_EXTENSIONS.any { name.endsWith(it) } ||
            mime.startsWith("text/") ||
            mime in TEXT_MIMES
        if (!looksText) return null
        if (file.length() > MAX_FILE_BYTES) return null
        return try {
            context.contentResolver.openInputStream(file.uri)?.use { stream ->
                val bytes = stream.readNBytes(MAX_FILE_BYTES.toInt())
                if (bytes.any { it == 0.toByte() }) return null // binary
                String(bytes, Charsets.UTF_8)
                    .replace(Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]"), "")
                    .take(MAX_CONTENT_CHARS)
            }
        } catch (e: Exception) {
            Timber.d(e, "Could not read %s", file.uri)
            null
        }
    }

    // ------------------------------------------------------------------
    // AppSearch plumbing
    // ------------------------------------------------------------------

    @Synchronized
    private fun openSession(): AppSearchSession? {
        session?.let { return it }
        return try {
            val manager = context.getSystemService(AppSearchManager::class.java)
                ?: return null
            val storage = LocalStorage.create(context, DB_NAME).get()
            val opened = storage.openSession().get()
            session = opened
            opened
        } catch (e: Exception) {
            Timber.w(e, "AppSearch session open failed")
            null
        }
    }

    private fun docId(relativePath: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(relativePath.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val DB_NAME = "copilot_files"
        const val MAX_FILES = 3_000
        const val MAX_FILE_BYTES = 2L * 1024 * 1024
        const val MAX_CONTENT_CHARS = 100_000
        const val MAX_SEARCH_RESULTS = 8
        const val BATCH_SIZE = 50

        val TEXT_EXTENSIONS = listOf(
            ".txt", ".md", ".markdown", ".json", ".jsonl", ".xml", ".html", ".htm",
            ".csv", ".tsv", ".log", ".kt", ".kts", ".java", ".py", ".js", ".ts",
            ".jsx", ".tsx", ".yaml", ".yml", ".toml", ".ini", ".cfg", ".conf",
            ".sh", ".bash", ".sql", ".css", ".adoc", ".rst", ".tex", ".srt",
        )
        val TEXT_MIMES = setOf(
            "application/json", "application/xml", "application/javascript",
            "application/x-yaml", "application/x-sh", "application/sql",
        )
    }
}
