package com.phuc.kinox

import android.net.Uri
import androidx.media3.common.ParserException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * Validate only the root media payload using bytes from the actual read.
 * No extra network request; replay every peeked byte to the extractor.
 * HLS child playlists, segments, keys and nonzero range reads are untouched.
 */
@UnstableApi
internal class InlineMediaDataSource(
    private val upstream: DataSource,
    private val rootUrl: String
) : DataSource {
    private var prefix = ByteArray(0)
    private var prefixOffset = 0
    private var checkRoot = false

    override fun addTransferListener(transferListener: TransferListener) =
        upstream.addTransferListener(transferListener)

    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun open(dataSpec: DataSpec): Long {
        prefix = ByteArray(0); prefixOffset = 0
        checkRoot = dataSpec.position == 0L && dataSpec.uri.toString() == rootUrl
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (checkRoot) {
            checkRoot = false
            val mime = upstream.responseHeaders.entries
                .firstOrNull { it.key.equals("Content-Type", true) }?.value?.firstOrNull().orEmpty()
            prefix = readMediaPrefix(rootUrl, mime) { bytes, start, count ->
                upstream.read(bytes, start, count)
            } ?: throw ParserException.createForMalformedContainer("Invalid root media payload", null)
        }
        if (prefixOffset < prefix.size) {
            val count = minOf(length, prefix.size - prefixOffset)
            prefix.copyInto(buffer, offset, prefixOffset, prefixOffset + count)
            prefixOffset += count
            return count
        }
        return upstream.read(buffer, offset, length)
    }

    override fun close() {
        prefix = ByteArray(0); prefixOffset = 0; checkRoot = false
        upstream.close()
    }
}
