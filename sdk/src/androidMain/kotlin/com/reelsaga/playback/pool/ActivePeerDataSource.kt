package com.reelsaga.playback.pool

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import `in`.reelsaga.delivery.DeliverySession
import `in`.reelsaga.delivery.media3.DeliveryDataSource
import java.io.IOException
import java.io.InterruptedIOException

/** Resolve the active grant per request so provisioning never delays manifests or warm playback. */
@UnstableApi
internal class ActivePeerDataSource(
    private val origin: DataSource.Factory,
    private val session: () -> DeliverySession?,
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var source: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        source?.addTransferListener(transferListener)
    }

    override fun open(spec: DataSpec): Long {
        check(source == null)
        val active = session()
        if (active != null && spec.httpMethod == DataSpec.HTTP_METHOD_GET &&
            spec.httpRequestHeaders.keys.none { it.equals("Range", ignoreCase = true) } &&
            active.descriptor.resolve(spec.uri.toString(), spec.position, spec.length) != null
        ) {
            try {
                return open(DeliveryDataSource(active, origin), spec)
            } catch (error: InterruptedIOException) {
                if (Thread.currentThread().isInterrupted) throw error
                close()
            } catch (_: IOException) {
                close()
            }
        }
        return open(origin.createDataSource(), spec)
    }

    private fun open(delegate: DataSource, spec: DataSpec): Long {
        source = delegate
        listeners.forEach(delegate::addTransferListener)
        return delegate.open(spec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        checkNotNull(source).read(buffer, offset, length)

    override fun getUri(): Uri? = source?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = source?.responseHeaders.orEmpty()

    override fun close() {
        val delegate = source
        source = null
        delegate?.close()
    }
}
