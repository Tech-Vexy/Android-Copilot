package com.copilot.android.agent.files

import android.content.Context
import android.net.Uri
import androidx.appsearch.app.AppSearchSchema
import androidx.appsearch.app.AppSearchSession
import androidx.appsearch.app.GenericDocument
import androidx.appsearch.app.GetByDocumentIdRequest
import androidx.appsearch.app.PutDocumentsRequest
import androidx.appsearch.app.SearchSpec
import androidx.appsearch.app.SetSchemaRequest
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
    private val sessionMutex = Mutex()

    private val _isIndexing = MutableStateFlow(false)
    val isIndexing: StateFlow<Boolean> = _isIndexing.asStateFlow()

    private var session: AppSearchSession? = null
    private var schemaEnsured = false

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
            runCatching { removeAllDocuments() }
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
                    .setResultCountPerPage(MAX_SEARCH_RESULTS)
                    .build()
                val results = appSearch.search(query.trim(), spec).use { searchResults ->
                    searchResults.getNextPageAsync().get()
                }
                if (results.isEmpty()) {
                    return@withContext "No indexed files matched '$query'."
                }
                buildString {
                    append("${results.size} match(es):\n")
                    results.take(MAX_SEARCH_RESULTS).forEach { result ->
                        val doc = result.genericDocument
                        val name = doc.getPropertyString(PROP_FILE_NAME) ?: "?"
                        val path = doc.getPropertyString(PROP_REL_PATH) ?: "?"
                        val content = doc.getPropertyString(PROP_CONTENT).orEmpty()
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
                var doc = getById(appSearch, docId(wanted))
                if (doc == null) {
                    // Fall back to matching on path suffix / bare file name.
                    val spec = SearchSpec.Builder()
                        .addFilterNamespaces(INDEX_NAMESPACE)
                        .setResultCountPerPage(50)
                        .build()
                    doc = appSearch.search(wanted.substringAfterLast('/'), spec).use { searchResults ->
                        searchResults.getNextPageAsync().get()
                    }.map { it.genericDocument }
                        .firstOrNull { d ->
                            val p = d.getPropertyString(PROP_REL_PATH).orEmpty()
                            val n = d.getPropertyString(PROP_FILE_NAME).orEmpty()
                            p == wanted || p.endsWith("/$wanted") || n == wanted
                        }
                }
                if (doc == null) {
                    return@withContext "No indexed file found at '$relativePath'. Use searchFiles first."
                }
                val name = doc.getPropertyString(PROP_FILE_NAME) ?: relativePath
                val content = doc.getPropertyString(PROP_CONTENT).orEmpty()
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

            removeAllDocuments(appSearch)

            var indexed = 0
            var skipped = 0
            val batch = mutableListOf<GenericDocument>()
            walk(root, "") { file, relPath ->
                if (indexed >= MAX_FILES) return@walk false
                val text = readText(file) ?: run { skipped++; return@walk true }
                batch += toDocument(relPath, file, text)
                indexed++
                if (batch.size >= BATCH_SIZE) {
                    putDocuments(appSearch, batch)
                    batch.clear()
                }
                true
            }
            if (batch.isNotEmpty()) putDocuments(appSearch, batch)

            preferences.setIndexStats(indexed)
            "Indexed $indexed file(s) from '${root.name ?: "folder"}' ($skipped skipped as binary/oversized)."
        } catch (e: Exception) {
            Timber.w(e, "Reindex failed")
            "Reindex failed: ${e.message}"
        } finally {
            _isIndexing.value = false
        }
    }

    private suspend fun walk(
        dir: DocumentFile,
        prefix: String,
        onFile: suspend (DocumentFile, String) -> Boolean,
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
    // AppSearch plumbing (all futures are resolved on Dispatchers.IO)
    // ------------------------------------------------------------------

    private suspend fun openSession(): AppSearchSession? {
        session?.let { return it }
        return sessionMutex.withLock {
            session?.let { return@withLock it }
            try {
                val opened = withContext(Dispatchers.IO) {
                    LocalStorage.createSearchSessionAsync(
                        LocalStorage.SearchContext.Builder(
                            context.applicationContext,
                            DB_NAME,
                        ).build(),
                    ).get()
                }
                ensureSchema(opened)
                session = opened
                opened
            } catch (e: Exception) {
                Timber.w(e, "AppSearch session open failed")
                null
            }
        }
    }

    private suspend fun ensureSchema(appSearch: AppSearchSession) {
        if (schemaEnsured) return
        val stringProp = { name: String, indexed: Boolean ->
            AppSearchSchema.StringPropertyConfig.Builder(name)
                .setCardinality(AppSearchSchema.PropertyConfig.CARDINALITY_OPTIONAL)
                .setIndexingType(
                    if (indexed) AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_EXACT_TERMS
                    else AppSearchSchema.StringPropertyConfig.INDEXING_TYPE_NONE,
                )
                .setTokenizerType(
                    if (indexed) AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_PLAIN
                    else AppSearchSchema.StringPropertyConfig.TOKENIZER_TYPE_NONE,
                )
                .build()
        }
        val schema = AppSearchSchema.Builder(SCHEMA_TYPE)
            .addProperty(stringProp(PROP_FILE_NAME, true))
            .addProperty(stringProp(PROP_REL_PATH, true))
            .addProperty(stringProp(PROP_CONTENT_URI, false))
            .addProperty(stringProp(PROP_CONTENT, true))
            .build()
        withContext(Dispatchers.IO) {
            appSearch.setSchemaAsync(SetSchemaRequest.Builder().addSchemas(schema).build()).get()
        }
        schemaEnsured = true
    }

    private suspend fun putDocuments(appSearch: AppSearchSession, docs: List<GenericDocument>) {
        withContext(Dispatchers.IO) {
            val request = PutDocumentsRequest.Builder()
                .addGenericDocuments(docs)
                .build()
            appSearch.putAsync(request).get().checkSuccess()
        }
    }

    private suspend fun getById(appSearch: AppSearchSession, id: String): GenericDocument? {
        val request = GetByDocumentIdRequest.Builder(INDEX_NAMESPACE)
            .addIds(id)
            .build()
        val result = withContext(Dispatchers.IO) {
            appSearch.getByDocumentIdAsync(request).get()
        }
        return result.successes[id]
    }

    private suspend fun removeAllDocuments(appSearch: AppSearchSession? = session) {
        val target = appSearch ?: return
        val spec = SearchSpec.Builder()
            .addFilterNamespaces(INDEX_NAMESPACE)
            .setResultCountPerPage(100)
            .build()
        withContext(Dispatchers.IO) {
            target.removeAsync("", spec).get()
        }
    }

    private fun toDocument(relativePath: String, file: DocumentFile, content: String): GenericDocument {
        return FileDocumentBuilder(INDEX_NAMESPACE, docId(relativePath), SCHEMA_TYPE)
            .setPropertyString(PROP_FILE_NAME, file.name ?: relativePath.substringAfterLast('/'))
            .setPropertyString(PROP_REL_PATH, relativePath)
            .setPropertyString(PROP_CONTENT_URI, file.uri.toString())
            .setPropertyString(PROP_CONTENT, content)
            .build()
    }

    /** Concrete self-type so [GenericDocument.Builder]'s fluent setters chain in Kotlin. */
    private class FileDocumentBuilder(namespace: String, id: String, schemaType: String) :
        GenericDocument.Builder<FileDocumentBuilder>(namespace, id, schemaType)

    private fun docId(relativePath: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(relativePath.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val DB_NAME = "copilot_files"
        const val INDEX_NAMESPACE = "files"
        const val SCHEMA_TYPE = "IndexedFile"
        const val PROP_FILE_NAME = "file_name"
        const val PROP_REL_PATH = "relative_path"
        const val PROP_CONTENT_URI = "content_uri"
        const val PROP_CONTENT = "content"

        const val MAX_FILES = 3_000
        const val MAX_FILE_BYTES = 2L * 1024 * 1024
        const val MAX_CONTENT_CHARS = 50_000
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
