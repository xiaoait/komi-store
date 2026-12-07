package zed.rainxch.details.data.translation

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@SuppressLint("SetJavaScriptEnabled")
internal class WebViewGoogleHttpTransport(
    private val context: Context,
    private val fallback: GoogleHttpTransport,
) : GoogleHttpTransport {
    private var webView: WebView? = null
    private var statusCode: Int = 200

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
    ): PlainHttpResponse =
        try {
            webViewGet(url, headers)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            fallback.get(url, headers)
        }

    private suspend fun webViewGet(
        url: String,
        headers: Map<String, String>,
    ): PlainHttpResponse =
        withContext(Dispatchers.Main) {
            try {
                withTimeout(WEBVIEW_TIMEOUT_MS) {
                    webViewLoad(url, headers)
                }
            } catch (e: TimeoutCancellationException) {
                throw RuntimeException("WebView load timed out after ${WEBVIEW_TIMEOUT_MS}ms")
            }
        }

    private suspend fun webViewLoad(
        url: String,
        headers: Map<String, String>,
    ): PlainHttpResponse {
        val view = getOrCreateWebView()
        return suspendCancellableCoroutine { continuation ->
            statusCode = 200
            view.webViewClient =
                object : WebViewClient() {
                    override fun onReceivedHttpError(
                        view: WebView,
                        request: WebResourceRequest,
                        errorResponse: WebResourceResponse,
                    ) {
                        if (request.isForMainFrame) {
                            statusCode = errorResponse.statusCode
                        }
                    }

                    override fun onReceivedError(
                        view: WebView,
                        request: WebResourceRequest,
                        error: WebResourceError,
                    ) {
                        if (request.isForMainFrame && continuation.isActive) {
                            continuation.resumeWithException(
                                RuntimeException("WebView load failed: ${error.description}"),
                            )
                        }
                    }

                    override fun onPageFinished(
                        view: WebView,
                        url: String,
                    ) {
                        view.evaluateJavascript("(document.body && document.body.innerText) || ''") { value ->
                            if (!continuation.isActive) return@evaluateJavascript
                            val body = value?.removeSurrounding("\"")?.let { unescapeJsString(it) }.orEmpty()
                            val cookies =
                                CookieManager.getInstance().getCookie(url).orEmpty()
                            val headerMap = mutableMapOf<String, List<String>>()
                            if (cookies.isNotEmpty()) {
                                headerMap["Set-Cookie"] =
                                    cookies.split("; ").filter { it.contains("=") }
                            }
                            continuation.resume(
                                PlainHttpResponse(
                                    statusCode = statusCode,
                                    headers = headerMap,
                                    body = body,
                                ),
                            )
                        }
                    }
                }
            continuation.invokeOnCancellation { view.stopLoading() }
            val requestHeaders = headers.filterKeys { it.equals("Cookie", ignoreCase = true).not() }
            view.loadUrl(url, requestHeaders)
        }
    }

    private fun getOrCreateWebView(): WebView =
        webView ?: WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = BROWSER_USER_AGENT
            webView = this
        }

    private fun unescapeJsString(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '\\' && i + 1 < value.length) {
                when (val next = value[i + 1]) {
                    'n' -> {
                        out.append('\n')
                    }

                    't' -> {
                        out.append('\t')
                    }

                    'r' -> {
                        out.append('\r')
                    }

                    '"' -> {
                        out.append('"')
                    }

                    '\\' -> {
                        out.append('\\')
                    }

                    'u' -> {
                        if (i + 5 < value.length) {
                            val code = value.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                out.append(code.toChar())
                                i += 4
                            } else {
                                out.append(next)
                            }
                        } else {
                            out.append(next)
                        }
                    }

                    else -> {
                        out.append(next)
                    }
                }
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private companion object {
        const val WEBVIEW_TIMEOUT_MS = 30_000L
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }
}
