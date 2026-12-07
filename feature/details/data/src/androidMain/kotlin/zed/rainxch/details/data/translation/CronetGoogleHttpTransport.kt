package zed.rainxch.details.data.translation

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.chromium.net.CronetEngine
import org.chromium.net.CronetException
import org.chromium.net.UrlRequest
import org.chromium.net.UrlResponseInfo
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class CronetGoogleHttpTransport(
    private val context: Context,
) : GoogleHttpTransport {
    private val engine: CronetEngine by lazy {
        CronetEngine.Builder(context).build()
    }

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
    ): PlainHttpResponse =
        suspendCancellableCoroutine { continuation ->
            val output = ByteArrayOutputStream()
            val callback =
                object : UrlRequest.Callback() {
                    override fun onRedirectReceived(
                        request: UrlRequest,
                        info: UrlResponseInfo,
                        newLocationUrl: String,
                    ) {
                        request.followRedirect()
                    }

                    override fun onResponseStarted(
                        request: UrlRequest,
                        info: UrlResponseInfo,
                    ) {
                        request.read(ByteBuffer.allocateDirect(READ_BUFFER_SIZE))
                    }

                    override fun onReadCompleted(
                        request: UrlRequest,
                        info: UrlResponseInfo,
                        byteBuffer: ByteBuffer,
                    ) {
                        byteBuffer.flip()
                        val bytes = ByteArray(byteBuffer.remaining())
                        byteBuffer.get(bytes)
                        output.write(bytes)
                        byteBuffer.clear()
                        request.read(byteBuffer)
                    }

                    override fun onSucceeded(
                        request: UrlRequest,
                        info: UrlResponseInfo,
                    ) {
                        continuation.resume(
                            PlainHttpResponse(
                                statusCode = info.httpStatusCode,
                                headers = info.allHeaders,
                                body = output.toString(Charsets.UTF_8),
                            ),
                        )
                    }

                    override fun onFailed(
                        request: UrlRequest,
                        info: UrlResponseInfo?,
                        error: CronetException,
                    ) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(error)
                        }
                    }

                    override fun onCanceled(
                        request: UrlRequest,
                        info: UrlResponseInfo?,
                    ) {
                        continuation.cancel()
                    }
                }
            val request =
                engine
                    .newUrlRequestBuilder(url, callback, executor)
                    .setHttpMethod("GET")
                    .apply {
                        headers.forEach { (name, value) -> addHeader(name, value) }
                    }.build()
            continuation.invokeOnCancellation { request.cancel() }
            try {
                request.start()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (continuation.isActive) {
                    continuation.resumeWithException(e)
                }
            }
        }

    private companion object {
        const val READ_BUFFER_SIZE = 32 * 1024
        val executor = Executors.newSingleThreadExecutor()
    }
}
