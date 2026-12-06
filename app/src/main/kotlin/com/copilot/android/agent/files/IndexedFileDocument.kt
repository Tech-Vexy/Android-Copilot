package com.copilot.android.agent.files

import androidx.appsearch.annotation.Document
import androidx.appsearch.annotation.DocumentCreationTimestampMillis
import androidx.appsearch.annotation.DocumentId
import androidx.appsearch.annotation.DocumentNamespace
import androidx.appsearch.annotation.DocumentPropertyName
import androidx.appsearch.annotation.DocumentScore
import androidx.appsearch.annotation.DocumentStringProperty
import androidx.appsearch.annotation.DocumentUpdateTimestampMillis
import androidx.appsearch.app.AppSearchDocument

internal const val INDEX_NAMESPACE = "files"

/**
 * One indexed text file inside the user-selected SAF folder.
 *
 * [content] holds the extracted plain text (truncated) so AppSearch can match
 * queries against the full body; [contentUri] keeps the SAF uri for re-reads.
 */
@Document
class IndexedFileDocument(
    @DocumentId
    @DocumentNamespace(INDEX_NAMESPACE)
    val id: String,
    @DocumentScore
    val score: Long = 0L,
    @DocumentCreationTimestampMillis
    val creationTimestampMillis: Long = 0L,
    @DocumentUpdateTimestampMillis
    val updateTimestampMillis: Long = 0L,
    @DocumentStringProperty
    @DocumentPropertyName("file_name")
    val fileName: String,
    @DocumentStringProperty
    @DocumentPropertyName("relative_path")
    val relativePath: String,
    @DocumentStringProperty
    @DocumentPropertyName("content_uri")
    val contentUri: String,
    @DocumentStringProperty
    @DocumentPropertyName("content")
    val content: String,
) : AppSearchDocument()
