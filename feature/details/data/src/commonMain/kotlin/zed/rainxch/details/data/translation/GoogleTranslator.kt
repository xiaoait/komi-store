package zed.rainxch.details.data.translation

import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.details.domain.model.TranslationResult

internal class GoogleTranslator(
    private val transport: GoogleHttpTransport,
    private val json: Json,
    private val apiKeyProvider: suspend () -> String? = { null },
    private val cloudTransport: GoogleHttpTransport = transport,
) : Translator {
    override val maxChunkSize: Int = 2000

    override val maxConcurrency: Int = 1

    private val cookieMutex = Mutex()
    private var cookies: String? = null

    override suspend fun translate(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
    ): TranslationResult {
        val apiKey = apiKeyProvider()?.takeIf { it.isNotBlank() }
        if (apiKey != null) {
            return translateWithCloudApi(text, targetLanguage, sourceLanguage, apiKey)
        }
        ensureCookies()
        val response = getTranslation(text, targetLanguage, sourceLanguage)
        if (response.statusCode !in SUCCESS_CODES) {
            throw RuntimeException("Google translate HTTP ${response.statusCode}: ${errorDetail(response.body)}")
        }
        val root =
            runCatching { json.parseToJsonElement(response.body).jsonArray }.getOrNull()
                ?: throw RuntimeException("Google translate unexpected response: ${response.body.take(200)}")
        val segments = root[0].jsonArray
        val translated =
            segments.joinToString("") { segment ->
                segment.jsonArray[0].jsonPrimitive.content
            }
        val detected =
            runCatching { root[2].jsonPrimitive.content }.getOrNull()

        return TranslationResult(
            translatedText = translated,
            detectedSourceLanguage = detected,
            provider = TranslationProvider.GOOGLE,
        )
    }

    private suspend fun translateWithCloudApi(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
        apiKey: String,
    ): TranslationResult {
        val url =
            "$CLOUD_API_URL?key=${apiKey.encodeURLParameter()}" +
                "&q=${text.encodeURLParameter()}" +
                "&source=${sourceLanguage.encodeURLParameter()}" +
                "&target=${targetLanguage.encodeURLParameter()}&format=text"
        val response =
            cloudTransport.get(
                url,
                mapOf(
                    "User-Agent" to BROWSER_USER_AGENT,
                    "Accept" to "application/json",
                    "Accept-Language" to ACCEPT_LANGUAGE,
                ),
            )
        if (response.statusCode !in SUCCESS_CODES) {
            throw RuntimeException("Google translate HTTP ${response.statusCode}: ${cloudErrorDetail(response.body)}")
        }
        val root =
            runCatching { json.parseToJsonElement(response.body) }.getOrNull()
                ?: throw RuntimeException("Google translate unexpected response: ${response.body.take(200)}")
        val translation =
            runCatching {
                root.jsonObject["data"]!!
                    .jsonObject["translations"]!!
                    .jsonArray[0]
                    .jsonObject["translatedText"]!!
                    .jsonPrimitive.content
            }.getOrNull()
                ?: throw RuntimeException("Google translate unexpected response: ${response.body.take(200)}")
        val detected =
            runCatching {
                root.jsonObject["data"]!!
                    .jsonObject["translations"]!!
                    .jsonArray[0]
                    .jsonObject["detectedSourceLanguage"]
                    ?.jsonPrimitive
                    ?.content
            }.getOrNull()
        return TranslationResult(
            translatedText = unescapeHtml(translation),
            detectedSourceLanguage = detected,
            provider = TranslationProvider.GOOGLE,
        )
    }

    private fun cloudErrorDetail(body: String): String {
        val message =
            runCatching {
                json
                    .parseToJsonElement(body)
                    .jsonObject["error"]
                    ?.jsonObject
                    ?.get("message")
                    ?.jsonPrimitive
                    ?.content
            }.getOrNull()
        if (!message.isNullOrBlank()) return message
        return errorDetail(body)
    }

    private fun unescapeHtml(value: String): String {
        var result = value
        val numeric = Regex("&#(\\d+);")
        result =
            numeric.replace(result) { match ->
                val code = match.groupValues[1].toIntOrNull()
                if (code != null) code.toChar().toString() else match.value
            }
        val hex = Regex("&#x([0-9a-fA-F]+);")
        result =
            hex.replace(result) { match ->
                val code = match.groupValues[1].toIntOrNull(16)
                if (code != null) code.toChar().toString() else match.value
            }
        return result
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
    }

    private suspend fun ensureCookies() {
        cookieMutex.withLock {
            if (cookies != null) return
            val response =
                try {
                    transport.get(
                        "https://translate.google.com/",
                        mapOf(
                            "User-Agent" to BROWSER_USER_AGENT,
                            "Accept-Language" to ACCEPT_LANGUAGE,
                        ),
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return
                }
            val pairs =
                response.headers
                    .headerValues("Set-Cookie")
                    .mapNotNull { it.substringBefore(";").takeIf { pair -> pair.contains("=") } }
            if (pairs.isNotEmpty()) cookies = pairs.joinToString("; ")
        }
    }

    private suspend fun getTranslation(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
    ): PlainHttpResponse {
        var url =
            "$BASE_URL?client=gtx&sl=${sourceLanguage.encodeURLParameter()}" +
                "&tl=${targetLanguage.encodeURLParameter()}&dt=t&q=${text.encodeURLParameter()}"
        var redirectCount = 0
        var retryCount = 0
        while (true) {
            val headers =
                buildMap {
                    put("User-Agent", BROWSER_USER_AGENT)
                    put("Accept", "*/*")
                    put("Accept-Language", ACCEPT_LANGUAGE)
                    put("Referer", "https://translate.google.com/")
                    put("Sec-Fetch-Dest", "empty")
                    put("Sec-Fetch-Mode", "cors")
                    put("Sec-Fetch-Site", "same-site")
                    put("Sec-CH-UA", SEC_CH_UA)
                    put("Sec-CH-UA-Mobile", "?1")
                    put("Sec-CH-UA-Platform", "\"Android\"")
                    cookies?.let { put("Cookie", it) }
                }
            val response = transport.get(url, headers)
            when {
                response.statusCode in REDIRECT_CODES -> {
                    if (redirectCount >= MAX_REDIRECTS) {
                        throw RuntimeException("Google translate too many redirects")
                    }
                    val location =
                        response.headers.headerValues("Location").firstOrNull()
                            ?: throw RuntimeException("Google translate HTTP ${response.statusCode}")
                    url = if (location.startsWith("http")) location else "$BASE_URL$location"
                    redirectCount++
                }

                response.statusCode == TOO_MANY_REQUESTS && retryCount < MAX_RETRIES -> {
                    val retryAfterMs =
                        response.headers
                            .headerValues("Retry-After")
                            .firstOrNull()
                            ?.toLongOrNull()
                            ?.times(1000)
                    delay(retryAfterMs ?: (RETRY_BASE_DELAY_MS shl retryCount))
                    retryCount++
                    redirectCount = 0
                }

                else -> {
                    return response
                }
            }
        }
    }

    private fun Map<String, List<String>>.headerValues(name: String): List<String> =
        entries.firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }?.value.orEmpty()

    private fun errorDetail(body: String): String {
        val title =
            Regex("<title>(.*?)</title>", RegexOption.IGNORE_CASE)
                .find(body)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()
        if (!title.isNullOrEmpty()) return title
        val text = body.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
        return text.take(200).ifEmpty { body.take(200) }
    }

    private companion object {
        const val BASE_URL = "https://translate.googleapis.com/translate_a/single"
        const val CLOUD_API_URL = "https://translation.googleapis.com/language/translate/v2"
        const val MAX_REDIRECTS = 2
        const val MAX_RETRIES = 3
        const val RETRY_BASE_DELAY_MS = 1000L
        const val TOO_MANY_REQUESTS = 429
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        const val SEC_CH_UA =
            "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not-A.Brand\";v=\"24\""
        const val ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9,en;q=0.8"
        val SUCCESS_CODES = 200..299
        val REDIRECT_CODES = listOf(301, 302, 303, 307, 308)
    }
}
