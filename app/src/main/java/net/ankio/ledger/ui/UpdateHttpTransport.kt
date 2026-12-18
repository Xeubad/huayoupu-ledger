package net.ankio.ledger.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class UpdateHttpTransport(
    private val policy: UpdateRoutePolicy,
    private val sources: UpdateSources,
    private val clock: () -> Long
) : UpdateTransport {
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(UPDATE_FIRST_BYTE_MS, TimeUnit.MILLISECONDS)
        .readTimeout(UPDATE_IDLE_MS, TimeUnit.MILLISECONDS)
        .build()
    private val active = mutableMapOf<Call, UpdateSource>()

    @Synchronized fun cancelAccelerators() {
        active.filterValues { it != UpdateSource.GITHUB }.keys.forEach(Call::cancel)
    }

    @Synchronized fun networkChanged(networkId: Any?) {
        sources.resetNetwork(networkId)
        active.keys.forEach(Call::cancel)
        client.connectionPool.evictAll()
    }

    @Synchronized private fun register(request: UpdateRequest, call: Call) {
        if (request.network != sources.generation()) throw UpdateNetworkChanged()
        if (request.source != UpdateSource.GITHUB && !sources.canAccelerate()) throw UpdateUnavailable()
        active[call] = request.source
    }

    @Synchronized private fun unregister(call: Call) { active.remove(call) }

    override suspend fun <T> read(request: UpdateRequest, block: suspend (UpdateResponse) -> T): T {
        val network = request.network
        val start = clock()
        var uri = policy.start(request.source, request.resource)
        var openCall: Call? = null
        var openResponse: Response? = null
        try {
            // 从初始 URL 一直计时到实际收到第一个内容字节，计入可能的两跳规范重定向。
            val response = withTimeoutOrNull(UPDATE_FIRST_BYTE_MS) {
                repeat(3) {
                    currentCoroutineContext().ensureActive()
                    val call = build(request, uri)
                    register(request, call)
                    openCall = call
                    val res = call.awaitResponse()
                    openResponse = res
                    if (res.code !in REDIRECTS) {
                        val input = res.body.byteStream()
                        val first = if (res.code == 200 || res.code == 206) {
                            call.readInterruptibly { input.read() }
                        } else -1
                        return@withTimeoutOrNull OpenResponse(res, call, input, first, clock() - start)
                    }
                    uri = policy.redirect(request.source, request.resource, uri,
                        res.header("Location") ?: throw UpdateTrustFailure("更新线路缺少重定向地址"))
                    res.close()
                    unregister(call)
                    openResponse = null
                    openCall = null
                }
                throw UpdateTrustFailure("更新线路重定向次数超限")
            } ?: throw UpdateTimeout()
            currentCoroutineContext().ensureActive()
            if (network != sources.generation()) throw UpdateNetworkChanged()
            return block(response)
        } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            if (network != sources.generation()) throw UpdateNetworkChanged()
            throw failure
        } finally {
            openCall?.let { call -> call.cancel(); unregister(call) }
            openResponse?.close()
        }
    }

    private fun build(request: UpdateRequest, uri: URI): Call {
        val builder = Request.Builder().url(uri.toASCIIString())
            .header("Accept-Encoding", "identity").header("Cache-Control", "no-cache")
        when {
            request.probeBytes != null -> builder.header("Range", "bytes=0-${request.probeBytes - 1}")
            request.offset > 0 -> {
                builder.header("Range", "bytes=${request.offset}-")
                builder.header("If-Range", requireNotNull(strongEtag(request.ifRange)))
            }
        }
        return client.newCall(builder.build())
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                continuation.resume(response) { _, value, _ -> value.close() }
            }
        })
    }

    private class OpenResponse(
        private val response: Response, private val call: Call,
        private val input: java.io.InputStream, private var first: Int,
        override val firstByteMs: Long
    ) : UpdateResponse {
        override val status get() = response.code
        override fun header(name: String) = response.header(name)
        override suspend fun read(buffer: ByteArray, limit: Int): Int {
            if (first >= 0) {
                buffer[0] = first.toByte()
                first = -1
                return 1
            }
            return call.readInterruptibly { input.read(buffer, 0, limit) }
        }
    }

    private companion object { val REDIRECTS = setOf(301, 302, 303, 307, 308) }
}

private suspend fun Call.readInterruptibly(read: () -> Int): Int = suspendCancellableCoroutine { continuation ->
    // 固定超时只限制单次阻塞读，协程取消会立即关闭 socket。
    continuation.invokeOnCancellation { cancel() }
    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
        if (!continuation.isActive) return@dispatch
        try {
            continuation.resume(read())
        } catch (failure: Exception) {
            continuation.resumeWithException(failure)
        }
    }
}
