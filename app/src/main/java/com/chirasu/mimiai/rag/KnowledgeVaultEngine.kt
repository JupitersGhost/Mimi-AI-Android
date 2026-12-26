package com.chirasu.mimiai.rag

import android.content.Context
import android.net.Uri
import com.chirasu.mimiai.crypto.PqcCryptoEngine
import com.chirasu.mimiai.crypto.PqcIdentityStore
import com.chirasu.mimiai.data.AppDatabase
import com.chirasu.mimiai.data.KnowledgeChunkEntity
import com.chirasu.mimiai.data.KnowledgeDocEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.zip.InflaterInputStream
import java.util.zip.ZipInputStream
import kotlin.math.ln

data class RagHit(
    val docId: String,
    val docTitle: String,
    val chunkIndex: Int,
    val score: Double,
    val text: String,
)

data class DecryptedVaultDoc(
    val id: String,
    val title: String,
    val mimeType: String,
    val tags: String,
    val sha3Hex: String,
    val createdAt: Long,
    val updatedAt: Long,
    val text: String,
)

/**
 * Sovereign Offline Personal Knowledge Base (Local Encrypted RAG).
 *
 * - Imports Markdown, plain text, code, JSON/CSV, and text-layer PDFs completely offline.
 * - Splits documents into overlapping semantic chunks (520 chars, 96 overlap).
 * - Encrypts every chunk payload at rest with **Hybrid ML-KEM-1024 + X25519 + AES-256-GCM**.
 * - Scores queries locally in <20ms via BM25 + exact phrase bonus, decrypting only top-K hits.
 */
class KnowledgeVaultEngine(
    private val context: Context,
    private val db: AppDatabase,
    private val pqcIdentity: PqcIdentityStore,
) {
    companion object {
        private const val CHUNK_SIZE = 520
        private const val CHUNK_OVERLAP = 96
        private const val RAG_AAD = "mimi_rag_chunk_v1"

        private val STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "are", "was", "were",
            "have", "has", "had", "not", "but", "what", "when", "where", "who", "how",
            "can", "will", "just", "into", "your", "about", "there", "their", "them",
        )

        /** Pure-JVM chunker with paragraph-aware boundary snapping. */
        fun chunkText(rawText: String, chunkSize: Int = CHUNK_SIZE, overlap: Int = CHUNK_OVERLAP): List<String> {
            val clean = rawText.replace("\r\n", "\n").trim()
            if (clean.isEmpty()) return emptyList()
            if (clean.length <= chunkSize) return listOf(clean)

            val chunks = mutableListOf<String>()
            var start = 0
            while (start < clean.length) {
                var end = (start + chunkSize).coerceAtMost(clean.length)
                if (end < clean.length) {
                    val newline = clean.lastIndexOf('\n', end)
                    val space = clean.lastIndexOf(' ', end)
                    when {
                        newline > start + (chunkSize / 2) -> end = newline
                        space > start + (chunkSize / 2) -> end = space
                    }
                }
                val slice = clean.substring(start, end).trim()
                if (slice.isNotEmpty()) chunks.add(slice)
                if (end >= clean.length) break
                start = (end - overlap).coerceAtLeast(start + 1)
            }
            return chunks
        }

        fun tokenize(text: String): List<String> =
            text.lowercase()
                .split(Regex("[^a-z0-9_]+"))
                .filter { it.length >= 2 && it !in STOP_WORDS }

        /** Lightweight pure-Kotlin PDF text extractor (uncompressed & FlateDecode BT..ET streams). */
        fun extractPdfText(pdfBytes: ByteArray): String {
            val latin = String(pdfBytes, Charsets.ISO_8859_1)
            val sb = StringBuilder()

            fun scrapeTextOperators(content: String) {
                val paren = Regex("""\(([^()\\]*(?:\\.[^()\\]*)*)\)\s*Tj""")
                paren.findAll(content).forEach { m ->
                    val decoded = unescapePdfLiteral(m.groupValues[1])
                    if (decoded.isNotBlank()) sb.append(decoded).append(' ')
                }
                val arrRegex = Regex("""\[(.*?)]\s*TJ""", RegexOption.DOT_MATCHES_ALL)
                val innerParen = Regex("""\(([^()\\]*(?:\\.[^()\\]*)*)\)""")
                arrRegex.findAll(content).forEach { m ->
                    innerParen.findAll(m.groupValues[1]).forEach { p ->
                        sb.append(unescapePdfLiteral(p.groupValues[1]))
                    }
                    sb.append(' ')
                }
            }

            // 1. Direct uncompressed text streams
            scrapeTextOperators(latin)

            // 2. FlateDecode compressed streams
            var searchFrom = 0
            while (true) {
                val streamIdx = latin.indexOf("stream", searchFrom)
                if (streamIdx < 0) break
                var dataStart = streamIdx + 6
                if (dataStart < pdfBytes.size && pdfBytes[dataStart] == '\r'.code.toByte()) dataStart++
                if (dataStart < pdfBytes.size && pdfBytes[dataStart] == '\n'.code.toByte()) dataStart++
                val endIdx = latin.indexOf("endstream", dataStart)
                if (endIdx < 0) break
                searchFrom = endIdx + 9
                val len = (endIdx - dataStart).coerceAtMost(2 * 1024 * 1024)
                if (len > 4) {
                    val slice = pdfBytes.copyOfRange(dataStart, dataStart + len)
                    runCatching {
                        InflaterInputStream(ByteArrayInputStream(slice)).use { it.readBytes() }
                    }.onSuccess { inflated ->
                        val text = String(inflated, Charsets.ISO_8859_1)
                        if (text.contains("Tj") || text.contains("TJ")) {
                            scrapeTextOperators(text)
                            sb.append('\n')
                        }
                    }
                }
            }
            return sb.toString().replace(Regex("[ \\t]+"), " ").replace(Regex("\n{3,}"), "\n\n").trim()
        }

        private fun unescapePdfLiteral(s: String): String =
            s.replace("\\n", "\n")
                .replace("\\r", "\r")
                .replace("\\t", " ")
                .replace("\\(", "(")
                .replace("\\)", ")")
                .replace("\\\\", "\\")

        private val TEXT_CONFIG_EXTENSIONS = setOf(
            "md", "txt", "sh", "bash", "zsh", "yaml", "yml", "toml", "conf", "cfg", "ini",
            "json", "csv", "xml", "sql", "env", "py", "kt", "kts", "java", "js", "ts", "tsx",
            "jsx", "rs", "go", "c", "h", "cpp", "hpp", "rb", "php", "css", "html", "service",
            "timer", "socket", "dockerfile", "makefile", "caddyfile", "gitignore", "properties",
        )

        fun isSupportedTextConfigName(fileName: String): Boolean {
            val base = fileName.substringAfterLast('/').lowercase()
            if (base.isBlank() || base.startsWith(".ds_store")) return false
            if (base in setOf("dockerfile", "makefile", "caddyfile", "vagrantfile", "justfile", "procfile")) return true
            val ext = base.substringAfterLast('.', "")
            return ext in TEXT_CONFIG_EXTENSIONS
        }

        /**
         * Extracts readable code/config/markdown files from a `.zip` archive (skipping binaries
         * and capping output at [maxTotalChars]) for Knowledge Vault RAG 2.0 ingestion.
         */
        fun extractZipTextConfigs(zipBytes: ByteArray, maxTotalChars: Int = 500_000): String {
            val sb = StringBuilder()
            var count = 0
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                while (sb.length < maxTotalChars) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && isSupportedTextConfigName(entry.name)) {
                        val raw = zis.readBytes()
                        // Skip files containing NUL bytes (binary) or exceeding 256 KB individually
                        if (raw.isNotEmpty() && raw.size <= 256 * 1024 && raw.none { it == 0.toByte() }) {
                            val text = String(raw, Charsets.UTF_8).trim()
                            if (text.isNotEmpty()) {
                                count++
                                sb.append("=== FILE: ").append(entry.name).append(" ===\n")
                                sb.append(text.take((maxTotalChars - sb.length).coerceAtLeast(0)))
                                sb.append("\n\n")
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
            return sb.toString().trim()
        }
    }

    /** Imports a document from an Android content URI (PDF, Markdown, code/config, or `.zip` config archive). */
    suspend fun importDocument(uri: Uri, displayName: String, tags: String = ""): KnowledgeDocEntity =
        withContext(Dispatchers.IO) {
            val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Could not read selected document.")
            val cleanName = displayName.substringAfterLast('/').ifBlank { "Document_${System.currentTimeMillis()}" }
            val isPdf = cleanName.endsWith(".pdf", ignoreCase = true) ||
                (rawBytes.size >= 4 && String(rawBytes, 0, 4, Charsets.US_ASCII) == "%PDF")
            val isZip = cleanName.endsWith(".zip", ignoreCase = true) ||
                (rawBytes.size >= 4 && rawBytes[0] == 0x50.toByte() && rawBytes[1] == 0x4B.toByte())
            val extracted = when {
                isPdf -> extractPdfText(rawBytes).ifBlank {
                    "PDF imported (${rawBytes.size / 1024} KB), but no selectable text layer was detected (scanned image PDF)."
                }
                isZip -> extractZipTextConfigs(rawBytes).ifBlank {
                    error("ZIP archive contained no supported text, code, or config files.")
                }
                else -> String(rawBytes, Charsets.UTF_8)
            }
            val mime = when {
                isPdf -> "application/pdf"
                isZip -> "application/zip"
                cleanName.endsWith(".yaml", true) || cleanName.endsWith(".yml", true) -> "text/yaml"
                cleanName.endsWith(".sh", true) -> "text/x-shellscript"
                cleanName.endsWith(".json", true) -> "application/json"
                cleanName.endsWith(".toml", true) || cleanName.endsWith(".conf", true) || cleanName.endsWith(".ini", true) -> "text/plain"
                else -> "text/markdown"
            }
            ingestText(
                title = cleanName.substringBeforeLast('.').ifBlank { cleanName },
                text = extracted,
                mimeType = mime,
                sourceUri = uri.toString(),
                tags = tags.ifBlank { if (isZip) "archive,config" else cleanName.substringAfterLast('.', "") },
                rawSizeBytes = rawBytes.size.toLong(),
            )
        }

    /** Ingests and PQC-encrypts a raw note or document directly into the offline RAG vault. */
    suspend fun ingestText(
        title: String,
        text: String,
        mimeType: String = "text/markdown",
        sourceUri: String = "manual",
        tags: String = "",
        rawSizeBytes: Long = text.toByteArray(Charsets.UTF_8).size.toLong(),
    ): KnowledgeDocEntity = withContext(Dispatchers.IO) {
        val docId = "doc_${UUID.randomUUID().toString().take(12)}"
        val chunks = chunkText(text)
        val sha3 = PqcCryptoEngine.sha3Hex(text.toByteArray(Charsets.UTF_8))
        val now = System.currentTimeMillis()
        val doc = KnowledgeDocEntity(
            id = docId,
            title = title.trim().ifBlank { "Untitled Note" },
            mimeType = mimeType,
            sourceUri = sourceUri,
            tags = tags.trim(),
            chunkCount = chunks.size,
            sizeBytes = rawSizeBytes,
            pqcEncrypted = true,
            sha3Hex = sha3,
            createdAt = now,
            updatedAt = now,
        )
        db.knowledgeDao().upsertDoc(doc)
        val chunkEntities = chunks.mapIndexed { idx, chunk ->
            val enc = pqcIdentity.encryptForSelf(chunk.toByteArray(Charsets.UTF_8), "$RAG_AAD:$docId:$idx")
            val tokens = tokenize("$title $tags $chunk").distinct().joinToString(" ")
            KnowledgeChunkEntity(
                docId = docId,
                chunkIndex = idx,
                encryptedPayloadB64 = PqcCryptoEngine.b64Encode(enc),
                keywordTokens = tokens,
                preview = chunk.take(110).replace('\n', ' '),
            )
        }
        if (chunkEntities.isNotEmpty()) db.knowledgeDao().insertChunks(chunkEntities)
        doc
    }

    suspend fun deleteDocument(docId: String) = withContext(Dispatchers.IO) {
        db.knowledgeDao().deleteChunksForDoc(docId)
        db.knowledgeDao().deleteDoc(docId)
    }

    /**
     * Offline BM25-style retrieval across all encrypted knowledge chunks.
     * Only the top [topK] highest-scoring chunks are decrypted with ML-KEM-1024 + AES-256-GCM.
     */
    suspend fun query(queryText: String, topK: Int = 4): List<RagHit> = withContext(Dispatchers.IO) {
        val qTokens = tokenize(queryText)
        if (qTokens.isEmpty()) return@withContext emptyList()
        val docsById = db.knowledgeDao().getAllDocs().associateBy { it.id }
        val allChunks = db.knowledgeDao().getAllChunks()
        if (allChunks.isEmpty()) return@withContext emptyList()

        val n = allChunks.size.toDouble()
        val docFreq = HashMap<String, Int>()
        val chunkTokenLists = allChunks.map { ch ->
            val set = ch.keywordTokens.split(' ').filter { it.isNotBlank() }.toSet()
            for (qt in qTokens) {
                if (qt in set) docFreq[qt] = (docFreq[qt] ?: 0) + 1
            }
            set
        }

        val scored = allChunks.mapIndexedNotNull { idx, ch ->
            val tokenSet = chunkTokenLists[idx]
            var score = 0.0
            for (qt in qTokens) {
                if (qt in tokenSet) {
                    val df = (docFreq[qt] ?: 1).toDouble()
                    val idf = ln(1.0 + (n - df + 0.5) / (df + 0.5))
                    score += idf
                }
            }
            if (ch.preview.contains(queryText.trim(), ignoreCase = true)) score += 2.5
            if (score > 0.0) ch to score else null
        }.sortedByDescending { it.second }.take(topK)

        scored.mapNotNull { (ch, score) ->
            val plain = runCatching {
                val raw = PqcCryptoEngine.b64Decode(ch.encryptedPayloadB64)
                String(pqcIdentity.decryptForSelf(raw, "$RAG_AAD:${ch.docId}:${ch.chunkIndex}"), Charsets.UTF_8)
            }.getOrNull() ?: return@mapNotNull null
            RagHit(
                docId = ch.docId,
                docTitle = docsById[ch.docId]?.title ?: "Knowledge Doc",
                chunkIndex = ch.chunkIndex,
                score = score,
                text = plain,
            )
        }
    }

    /** Formats RAG hits into a compact citation block for prompt injection. */
    fun formatContextBlock(hits: List<RagHit>): String {
        if (hits.isEmpty()) return ""
        return buildString {
            appendLine("[OFFLINE ENCRYPTED KNOWLEDGE VAULT — RELEVANT EXCERPTS]")
            hits.forEachIndexed { idx, h ->
                appendLine("(${idx + 1}) Source: ${h.docTitle} [chunk #${h.chunkIndex + 1}]")
                appendLine(h.text.take(500))
                appendLine()
            }
            append("Cite source titles when using facts from these excerpts.")
        }
    }

    /**
     * Decrypts and formats Knowledge Vault documents explicitly pinned to the current conversation,
     * keeping total injected text bounded by [maxChars].
     */
    suspend fun loadPinnedContext(docIds: List<String>, maxChars: Int = 4500): String = withContext(Dispatchers.IO) {
        if (docIds.isEmpty()) return@withContext ""
        val docsById = db.knowledgeDao().getAllDocs().associateBy { it.id }
        val allChunks = db.knowledgeDao().getAllChunks().groupBy { it.docId }
        val sb = StringBuilder()
        var included = 0
        for (docId in docIds.distinct()) {
            val doc = docsById[docId] ?: continue
            val chunks = allChunks[docId]?.sortedBy { it.chunkIndex }.orEmpty()
            if (chunks.isEmpty()) continue
            val decrypted = chunks.mapNotNull { ch ->
                runCatching {
                    val raw = PqcCryptoEngine.b64Decode(ch.encryptedPayloadB64)
                    String(pqcIdentity.decryptForSelf(raw, "$RAG_AAD:${ch.docId}:${ch.chunkIndex}"), Charsets.UTF_8)
                }.getOrNull()
            }.joinToString("\n")
            if (decrypted.isBlank()) continue
            val remaining = maxChars - sb.length
            if (remaining < 120) break
            if (included == 0) {
                sb.appendLine("[PINNED KNOWLEDGE VAULT DOCUMENTS FOR THIS CONVERSATION]")
            }
            included++
            sb.appendLine("--- Pinned Doc: ${doc.title} (${doc.mimeType}) ---")
            sb.appendLine(decrypted.take((remaining - 80).coerceAtLeast(100)))
            sb.appendLine()
        }
        sb.toString().trim()
    }

    /** Exports decrypted Knowledge Vault docs for encrypted backup / PQC Mirror Sync. */
    suspend fun exportDecryptedDocs(): List<DecryptedVaultDoc> = withContext(Dispatchers.IO) {
        val docs = db.knowledgeDao().getAllDocs()
        val chunksByDoc = db.knowledgeDao().getAllChunks().groupBy { it.docId }
        docs.mapNotNull { doc ->
            val chunks = chunksByDoc[doc.id]?.sortedBy { it.chunkIndex }.orEmpty()
            val text = chunks.mapNotNull { ch ->
                runCatching {
                    val raw = PqcCryptoEngine.b64Decode(ch.encryptedPayloadB64)
                    String(pqcIdentity.decryptForSelf(raw, "$RAG_AAD:${ch.docId}:${ch.chunkIndex}"), Charsets.UTF_8)
                }.getOrNull()
            }.joinToString("\n")
            if (text.isBlank()) return@mapNotNull null
            DecryptedVaultDoc(
                id = doc.id,
                title = doc.title,
                mimeType = doc.mimeType,
                tags = doc.tags,
                sha3Hex = doc.sha3Hex,
                createdAt = doc.createdAt,
                updatedAt = doc.updatedAt,
                text = text,
            )
        }
    }

    /**
     * Merges decrypted Knowledge Vault docs from a backup or peer PQC Mirror Sync, re-encrypting
     * every chunk under THIS device's own ML-KEM-1024 + X25519 identity key. Skips docs already
     * present by ID or identical SHA3-256 content hash.
     */
    suspend fun mergeDecryptedDocs(incoming: List<DecryptedVaultDoc>): Int = withContext(Dispatchers.IO) {
        if (incoming.isEmpty()) return@withContext 0
        val existing = db.knowledgeDao().getAllDocs()
        val existingIds = existing.map { it.id }.toHashSet()
        val existingHashes = existing.map { it.sha3Hex }.filter { it.isNotBlank() }.toHashSet()
        var added = 0
        for (doc in incoming) {
            if (doc.id in existingIds || (doc.sha3Hex.isNotBlank() && doc.sha3Hex in existingHashes)) continue
            if (doc.text.isBlank()) continue
            ingestText(
                title = doc.title,
                text = doc.text,
                mimeType = doc.mimeType,
                sourceUri = "pqc-sync",
                tags = doc.tags,
            )
            added++
        }
        added
    }
}
