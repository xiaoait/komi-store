package zed.rainxch.details.data.translation

import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.details.domain.model.TranslationResult
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

@OptIn(ExperimentalTime::class)
internal class BingTranslator(
    private val httpClient: () -> HttpClient,
    private val json: Json,
) : Translator {
    override val maxChunkSize: Int = 1_000

    private val configMutex = Mutex()
    private var config: BingConfig? = null

    override suspend fun translate(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
    ): TranslationResult {
        val target = mapLanguageCode(targetLanguage, isTarget = true)
        val source = mapLanguageCode(sourceLanguage, isTarget = false)
        return try {
            translateWithConfig(config(), text, target, source)
        } catch (e: BingAuthException) {
            configMutex.withLock { config = null }
            translateWithConfig(config(), text, target, source)
        }
    }

    private suspend fun translateWithConfig(
        cfg: BingConfig,
        text: String,
        target: String,
        source: String,
    ): TranslationResult {
        val formParameters =
            Parameters.build {
                append("fromLang", source)
                append("text", text)
                append("to", target)
                append("token", cfg.token)
                append("key", cfg.key)
                append("tryFetchingGenderDebiasedTranslations", "true")
            }
        val url = "https://${cfg.host}/ttranslatev3?isVertical=1&IG=${cfg.ig}&IID=${cfg.iid}"
        val firstResponse = postTranslate(url, formParameters)
        val response =
            if (firstResponse.status in REDIRECT_STATUSES) {
                val location =
                    firstResponse.headers[HttpHeaders.Location]
                        ?: throw RuntimeException("Bing translate HTTP ${firstResponse.status.value}")
                val redirectUrl =
                    if (location.startsWith("http")) location else "https://${cfg.host}$location"
                if (location.startsWith("http")) {
                    configMutex.withLock {
                        if (config?.ig == cfg.ig) config = cfg.copy(host = Url(redirectUrl).host)
                    }
                }
                postTranslate(redirectUrl, formParameters)
            } else {
                firstResponse
            }

        if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.BadRequest) {
            throw BingAuthException("Bing translate rejected with ${response.status.value}")
        }

        val body = response.bodyAsText()
        if (!response.status.isSuccess()) {
            throw RuntimeException("Bing translate HTTP ${response.status.value}: ${body.take(200)}")
        }

        val first =
            runCatching {
                json
                    .parseToJsonElement(body)
                    .jsonArray
                    .firstOrNull()
                    ?.jsonObject
            }.getOrNull()
                ?: throw RuntimeException("Bing translate unexpected response: ${body.take(200)}")
        val translation =
            first["translations"]
                ?.jsonArray
                ?.firstOrNull()
                ?.jsonObject
                ?.get("text")
                ?.jsonPrimitive
                ?.content
                ?: throw RuntimeException("Bing translate response missing translation")
        val detected =
            first["detectedLanguage"]
                ?.jsonObject
                ?.get("language")
                ?.jsonPrimitive
                ?.content
                ?.takeIf { it.isNotBlank() }

        return TranslationResult(
            translatedText = translation,
            detectedSourceLanguage = detected,
            provider = TranslationProvider.BING,
        )
    }

    private suspend fun postTranslate(
        url: String,
        formParameters: Parameters,
    ): HttpResponse =
        httpClient().submitForm(
            url = url,
            formParameters = formParameters,
        ) {
            header(HttpHeaders.UserAgent, BROWSER_USER_AGENT)
            header(HttpHeaders.Referrer, "https://www.bing.com/translator")
        }

    private suspend fun config(): BingConfig =
        configMutex.withLock {
            val cached = config
            if (cached != null && !cached.isExpired()) return cached
            val fresh = fetchConfig()
            config = fresh
            fresh
        }

    private suspend fun fetchConfig(): BingConfig {
        var lastError: Exception? = null
        for (host in CONFIG_HOSTS) {
            try {
                return fetchConfigFrom(host)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: RuntimeException("Bing translate config missing")
    }

    private suspend fun fetchConfigFrom(host: String): BingConfig {
        val response =
            httpClient().get("https://$host/translator") {
                header(HttpHeaders.UserAgent, BROWSER_USER_AGENT)
            }
        val html = response.bodyAsText()
        val ig =
            Regex("""IG:"([^"]+)"""").find(html)?.groupValues?.get(1)
                ?: throw RuntimeException("Bing translate config missing IG")
        val iid =
            Regex("""data-iid="([^"]+)"""").find(html)?.groupValues?.get(1)
                ?: throw RuntimeException("Bing translate config missing IID")
        val abuse =
            Regex("""params_AbusePreventionHelper\s*=\s*(\[[^\]]+\])""").find(html)?.groupValues?.get(1)
                ?: throw RuntimeException("Bing translate config missing AbusePrevention params")
        val params = json.parseToJsonElement(abuse).jsonArray
        val key = params[0].jsonPrimitive.content
        val token = params[1].jsonPrimitive.content
        val expiryIntervalMs = params[2].jsonPrimitive.content.toLong()
        return BingConfig(
            host = response.call.request.url.host,
            ig = ig,
            iid = iid,
            key = key,
            token = token,
            tokenTimestampMs = key.toLongOrNull() ?: Clock.System.now().toEpochMilliseconds(),
            tokenExpiryIntervalMs = expiryIntervalMs,
        )
    }

    private fun mapLanguageCode(
        code: String,
        isTarget: Boolean,
    ): String =
        when (code.lowercase()) {
            "", "auto" -> if (isTarget) throw RuntimeException("Bing target language required (got '$code')") else "auto-detect"
            "zh", "zh-cn", "zh-hans" -> "zh-Hans"
            "zh-tw", "zh-hant" -> "zh-Hant"
            "no" -> "nb"
            "pt-br" -> "pt"
            else -> code.lowercase().substringBefore('-')
        }

    private data class BingConfig(
        val host: String,
        val ig: String,
        val iid: String,
        val key: String,
        val token: String,
        val tokenTimestampMs: Long,
        val tokenExpiryIntervalMs: Long,
    ) {
        fun isExpired(): Boolean = Clock.System.now().toEpochMilliseconds() - tokenTimestampMs > tokenExpiryIntervalMs
    }

    private class BingAuthException(
        message: String,
    ) : RuntimeException(message)

    private companion object {
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        val CONFIG_HOSTS = listOf("cn.bing.com", "www.bing.com")

        val REDIRECT_STATUSES =
            listOf(
                HttpStatusCode.MovedPermanently,
                HttpStatusCode.Found,
                HttpStatusCode.SeeOther,
                HttpStatusCode.TemporaryRedirect,
                HttpStatusCode.PermanentRedirect,
            )
    }
}
