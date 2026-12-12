package com.example.ember.engine

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import java.io.IOException

/**
 * Bounded-chunk HTTP DataSource modeled directly on Echo Music's `ChunkedDataSource`:
 * 1) Injects per-URL matched HTTP client headers (`User-Agent`, `Origin`, `Referer`) so `c=`/`cver=`
 *    in YouTube `googlevideo.com` URLs always match request headers (prevents 403/throttling).
 * 2) Splits unbounded `googlevideo.com` requests into bounded 512KB–1MB `Range` windows using
 *    the `clen=` query parameter, preventing YouTube CDN's ~15KB/s continuous stream throttling.
 */
@OptIn(UnstableApi::class)
class ChunkedDataSource(
    private val upstreamFactory: HttpDataSource.Factory,
    private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
    private val customHeadersProvider: ((Uri) -> Map<String, String>)? = null
) : DataSource {

    companion object {
        const val DEFAULT_CHUNK_SIZE_BYTES = 768 * 1024L // 768 KB bounded chunks

        data class ChunkRange(
            val start: Long,
            val endInclusive: Long,
            val length: Long
        )

        /**
         * Pure function computing the next bounded range request for chunked GoogleVideo playback.
         */
        fun computeNextChunkSpec(
            readPosition: Long,
            remainingRequestedBytes: Long,
            knownTotalLength: Long,
            chunkSize: Long
        ): ChunkRange? {
            if (remainingRequestedBytes == 0L) return null
            if (knownTotalLength > 0L && readPosition >= knownTotalLength) return null

            val maxChunk = if (remainingRequestedBytes != C.LENGTH_UNSET.toLong()) {
                minOf(chunkSize, remainingRequestedBytes)
            } else {
                chunkSize
            }

            val resolvedLength = if (knownTotalLength > 0L) {
                minOf(maxChunk, knownTotalLength - readPosition)
            } else {
                maxChunk
            }
            if (resolvedLength <= 0L) return null
            return ChunkRange(
                start = readPosition,
                endInclusive = readPosition + resolvedLength - 1L,
                length = resolvedLength
            )
        }
    }

    private var upstream: HttpDataSource? = null
    private val listeners = mutableListOf<TransferListener>()
    private var baseDataSpec: DataSpec? = null
    private var readPosition: Long = 0L
    private var bytesRemainingTotal: Long = C.LENGTH_UNSET.toLong()
    private var knownTotalLength: Long = C.LENGTH_UNSET.toLong()
    private var currentChunkRemaining: Long = 0L
    private var isChunkedMode: Boolean = false
    private var opened: Boolean = false

    class Factory(
        private val upstreamFactory: HttpDataSource.Factory,
        private val chunkSizeBytes: Long = DEFAULT_CHUNK_SIZE_BYTES,
        private val customHeadersProvider: ((Uri) -> Map<String, String>)? = null
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            ChunkedDataSource(upstreamFactory, chunkSizeBytes, customHeadersProvider)
    }

    override fun addTransferListener(transferListener: TransferListener) {
        listeners.add(transferListener)
        upstream?.addTransferListener(transferListener)
    }

    @Throws(IOException::class)
    override fun open(dataSpec: DataSpec): Long {
        baseDataSpec = dataSpec
        readPosition = dataSpec.position
        bytesRemainingTotal = dataSpec.length

        val uriStr = dataSpec.uri.toString()
        val isGoogleVideo = uriStr.contains("googlevideo.com", ignoreCase = true)
        val clen = if (isGoogleVideo) PlayerClientCatalog.extractContentLengthFromUrl(uriStr) else -1L
        knownTotalLength = if (clen > 0L) clen else C.LENGTH_UNSET.toLong()

        val shouldChunk = isGoogleVideo &&
            dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET &&
            knownTotalLength > 0L &&
            (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > chunkSizeBytes)

        isChunkedMode = shouldChunk
        opened = true

        if (!shouldChunk) {
            val ds = createConfiguredUpstream(dataSpec.uri)
            upstream = ds
            val len = ds.open(dataSpec)
            currentChunkRemaining = len
            return len
        }

        openNextChunk()
        return if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
            minOf(dataSpec.length, knownTotalLength - readPosition).coerceAtLeast(0L)
        } else {
            (knownTotalLength - readPosition).coerceAtLeast(0L)
        }
    }

    @Throws(IOException::class)
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!opened) return C.RESULT_END_OF_INPUT

        if (!isChunkedMode) {
            return upstream?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        }

        if (bytesRemainingTotal == 0L || (knownTotalLength > 0L && readPosition >= knownTotalLength)) {
            return C.RESULT_END_OF_INPUT
        }

        if (currentChunkRemaining == 0L) {
            closeUpstreamOnly()
            if (!openNextChunk()) {
                return C.RESULT_END_OF_INPUT
            }
        }

        val maxToRead = if (currentChunkRemaining > 0L) {
            minOf(length.toLong(), currentChunkRemaining).toInt()
        } else {
            length
        }

        val bytesRead = upstream?.read(buffer, offset, maxToRead) ?: C.RESULT_END_OF_INPUT
        if (bytesRead == C.RESULT_END_OF_INPUT) {
            // Unexpected EOF before known total length? Check if more chunks remain
            return if (knownTotalLength > 0L && readPosition < knownTotalLength) {
                closeUpstreamOnly()
                if (!openNextChunk()) return C.RESULT_END_OF_INPUT
                val retryRead = upstream?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
                if (retryRead > 0) advanceCounters(retryRead)
                retryRead
            } else {
                C.RESULT_END_OF_INPUT
            }
        }

        if (bytesRead > 0) {
            advanceCounters(bytesRead)
        }
        return bytesRead
    }

    private fun advanceCounters(bytesRead: Int) {
        readPosition += bytesRead
        if (currentChunkRemaining > 0L) {
            currentChunkRemaining = (currentChunkRemaining - bytesRead).coerceAtLeast(0L)
        }
        if (bytesRemainingTotal != C.LENGTH_UNSET.toLong()) {
            bytesRemainingTotal = (bytesRemainingTotal - bytesRead).coerceAtLeast(0L)
        }
    }

    @Throws(IOException::class)
    private fun openNextChunk(): Boolean {
        val base = baseDataSpec ?: return false
        val range = computeNextChunkSpec(
            readPosition = readPosition,
            remainingRequestedBytes = bytesRemainingTotal,
            knownTotalLength = knownTotalLength,
            chunkSize = chunkSizeBytes
        ) ?: return false

        val chunkSpec = base.buildUpon()
            .setPosition(range.start)
            .setLength(range.length)
            .build()

        val ds = createConfiguredUpstream(chunkSpec.uri)
        upstream = ds
        val openedLen = ds.open(chunkSpec)
        currentChunkRemaining = if (openedLen != C.LENGTH_UNSET.toLong()) openedLen else range.length
        return true
    }

    private fun createConfiguredUpstream(uri: Uri): HttpDataSource {
        val ds = upstreamFactory.createDataSource()
        listeners.forEach { ds.addTransferListener(it) }
        val headers = LinkedHashMap<String, String>()
        headers.putAll(PlayerClientCatalog.headersForStreamUrl(uri.toString()))
        customHeadersProvider?.invoke(uri)?.let { headers.putAll(it) }
        headers.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) {
                ds.setRequestProperty(k, v)
            }
        }
        return ds
    }

    override fun getUri(): Uri? = upstream?.uri ?: baseDataSpec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        upstream?.responseHeaders ?: emptyMap()

    @Throws(IOException::class)
    override fun close() {
        opened = false
        closeUpstreamOnly()
    }

    private fun closeUpstreamOnly() {
        try {
            upstream?.close()
        } catch (_: Throwable) {
        } finally {
            upstream = null
        }
    }
}
