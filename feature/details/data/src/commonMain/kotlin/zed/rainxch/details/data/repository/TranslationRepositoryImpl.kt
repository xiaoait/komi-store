package zed.rainxch.details.data.repository

import co.touchlab.kermit.Logger
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import zed.rainxch.core.data.network.TranslationClientProvider
import zed.rainxch.core.data.services.LocalizationManager
import zed.rainxch.core.domain.model.settings.TranslationProvider
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.details.data.translation.BingTranslator
import zed.rainxch.details.data.translation.DeeplTranslator
import zed.rainxch.details.data.translation.GoogleHttpTransport
import zed.rainxch.details.data.translation.GoogleTranslator
import zed.rainxch.details.data.translation.KtorGoogleHttpTransport
import zed.rainxch.details.data.translation.LibreTranslator
import zed.rainxch.details.data.translation.MicrosoftTranslator
import zed.rainxch.details.data.translation.TranslationProviderNotConfiguredException
import zed.rainxch.details.data.translation.Translator
import zed.rainxch.details.data.translation.YoudaoTranslator
import zed.rainxch.details.domain.model.TranslationFailedException
import zed.rainxch.details.domain.model.TranslationResult
import zed.rainxch.details.domain.repository.TranslationRepository
import zed.rainxch.details.domain.util.isChineseDominantText
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

class TranslationRepositoryImpl(
    private val localizationManager: LocalizationManager,
    private val clientProvider: TranslationClientProvider,
    private val tweaksRepository: TweaksRepository,
    private val googleHttpTransport: GoogleHttpTransport,
) : TranslationRepository {
    private val httpClient: HttpClient get() = clientProvider.client

    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    private val googleTranslator: GoogleTranslator =
        GoogleTranslator(
            transport = googleHttpTransport,
            json = json,
            apiKeyProvider = {
                tweaksRepository.getGoogleApiKey().first().takeIf { it.isNotBlank() }
            },
            cloudTransport = KtorGoogleHttpTransport(httpClient = { httpClient }),
        )

    private val bingTranslator: BingTranslator =
        BingTranslator(httpClient = { httpClient }, json = json)

    // Session verdicts: a provider that returned a short text unchanged
    // is not retried for the same text again this process, so the
    // fallback costs at most one extra request per text per provider.
    private val unchangedVerdicts = mutableSetOf<String>()

    private val cacheMutex = Mutex()
    private val cache = LinkedHashMap<CacheKey, CachedTranslation>(MAX_CACHE_SIZE, 0.75f, true)

    // Identical texts requested by several surfaces at once share one
    // in flight translation instead of one request per surface.
    private val inFlightMutex = Mutex()
    private val inFlight = mutableMapOf<CacheKey, CompletableDeferred<TranslationResult>>()

    @OptIn(ExperimentalTime::class)
    override suspend fun translate(
        text: String,
        targetLanguage: String,
        sourceLanguage: String,
        skipSameLanguage: Boolean,
    ): TranslationResult {
        // Same-language skip for auto-translate only; manual buttons pass
        // false and always run. Chinese text from AtomGit/Gitee/GitLab
        // sent zh-to-zh wastes quota and can earn a translated-by label.
        val normalizedTarget =
            targetLanguage
                .trim()
                .lowercase()
                .replace('_', '-')
                .substringBefore('-')
        Logger.d {
            "Translation: target=$normalizedTarget source=$sourceLanguage " +
                "original=${text.take(40)}"
        }
        // Chinese originals are never auto translated away, even if a
        // stored target leaked English; manual translation opts out by
        // passing skipSameLanguage false.
        if (skipSameLanguage && normalizedTarget != "zh" && isAlreadyChinese(text, "zh")) {
            Logger.d { "Translation: keeping Chinese original, target was $normalizedTarget" }
            return TranslationResult(
                translatedText = text,
                detectedSourceLanguage = "zh",
                provider = null,
            )
        }
        if (skipSameLanguage && isAlreadyChinese(text, normalizedTarget)) {
            Logger.d { "Translation: skip same-language zh text, keeping original" }
            return TranslationResult(
                translatedText = text,
                detectedSourceLanguage = "zh",
                provider = null,
            )
        }
        val cacheKey = CacheKey(CACHE_NAMESPACE_VERSION, text, normalizedTarget, sourceLanguage)

        cacheMutex.withLock {
            // Entries written under an older cache namespace are not
            // blanket ignored: a still valid entry migrates to the
            // current namespace and costs no retranslation, only an
            // entry that fails validation (poisoned near identical
            // English stored as success) is evicted and retranslated.
            val keysToCheck =
                listOf(cacheKey) +
                    (CACHE_NAMESPACE_VERSION - 1 downTo 1).map { version ->
                        cacheKey.copy(namespaceVersion = version)
                    }
            for (key in keysToCheck) {
                val cached = cache[key] ?: continue
                val valid =
                    isValidTranslation(text, cached.result.translatedText, normalizedTarget)
                if (!cached.isExpired() && valid) {
                    if (key != cacheKey) {
                        cache.remove(key)
                        cache[cacheKey] = cached
                        Logger.d { "Translation: migrated valid legacy cache entry" }
                    }
                    return cached.result
                }
                if (!valid) {
                    Logger.d { "Translation: evicting invalid cached result" }
                }
                cache.remove(key)
            }
        }

        // Dedupe identical in flight requests across surfaces: the
        // first caller runs the translation, later callers await the
        // same result, so one text costs one provider request.
        val (deferred, isOwner) =
            inFlightMutex.withLock {
                val existing = inFlight[cacheKey]
                if (existing != null) {
                    existing to false
                } else {
                    val created = CompletableDeferred<TranslationResult>()
                    inFlight[cacheKey] = created
                    created to true
                }
            }
        if (!isOwner) return deferred.await()
        try {
            val result = translateUncached(text, normalizedTarget, sourceLanguage, cacheKey)
            deferred.complete(result)
            return result
        } catch (e: Throwable) {
            deferred.completeExceptionally(e)
            throw e
        } finally {
            inFlightMutex.withLock { inFlight.remove(cacheKey) }
        }
    }

    private suspend fun translateUncached(
        text: String,
        normalizedTarget: String,
        sourceLanguage: String,
        cacheKey: CacheKey,
    ): TranslationResult {
        val protection = protectFromTranslation(text)

        val reasons = mutableListOf<String>()
        var unchangedResult: TranslationResult? = null
        var fallbackAttempts = 0
        for ((provider, translator) in orderedTranslators()) {
            val verdictKey = "$provider|${text.hashCode()}|$normalizedTarget"
            if (verdictKey in unchangedVerdicts) continue
            try {
                // Fallback providers after an unchanged result get a short
                // timeout so added latency stays bounded; the first
                // provider keeps its normal budget.
                val result =
                    if (unchangedResult == null) {
                        translateWith(provider, translator, protection, normalizedTarget, sourceLanguage)
                    } else {
                        fallbackAttempts++
                        withTimeoutOrNull(FALLBACK_TIMEOUT_MS) {
                            translateWith(provider, translator, protection, normalizedTarget, sourceLanguage)
                        } ?: continue
                    }
                // Short phrases can come back unchanged, or near identical
                // in the source language, from one provider while another
                // translates them. Treating that as success left cards
                // and detail headers in English with a show original
                // chip, and caching it poisoned those exact texts for
                // the cache lifetime, so validate every result, keep
                // trying the next provider, and never cache a failure.
                if (!isValidTranslation(text, result.translatedText, normalizedTarget)) {
                    unchangedResult = result
                    // Only a short non Chinese text earns one fallback
                    // provider try; anything else fails here instead
                    // of spending more requests.
                    if (!shouldTryFallbackProvider(text, normalizedTarget)) {
                        Logger.d {
                            "Translation: $provider returned invalid result, " +
                                "no fallback for this text"
                        }
                        break
                    }
                    unchangedVerdicts += verdictKey
                    Logger.d {
                        "Translation: $provider returned invalid result for " +
                            "target=$normalizedTarget, trying next provider"
                    }
                    continue
                }
                cacheMutex.withLock {
                    if (cache.size >= MAX_CACHE_SIZE) {
                        val firstKey = cache.keys.first()
                        cache.remove(firstKey)
                    }
                    cache[cacheKey] = CachedTranslation(result)
                }
                return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reasons += failureReason(provider, e)
                // Offline or rate limited answers will not improve on
                // the next provider within this call, so stop instead
                // of spending one request per provider.
                if (isOfflineOrRateLimited(e)) {
                    Logger.d { "Translation: $provider offline or rate limited, stopping" }
                    break
                }
            }
        }
        if (unchangedResult != null) {
            // Unchanged text is not a translation. Accepting it flipped
            // cards and detail headers back to English with a show
            // original chip, so surface failure and let retry or the
            // manual button handle it.
            throw TranslationFailedException("providers returned text unchanged")
        }
        throw TranslationFailedException(reasons.distinct().joinToString("; "))
    }

    private suspend fun translateWith(
        provider: TranslationProvider,
        translator: Translator,
        protection: TranslationProtection,
        targetLanguage: String,
        sourceLanguage: String,
    ): TranslationResult {
        val chunks = chunkText(protection.maskedText, translator.maxChunkSize)
        val semaphore = Semaphore(translator.maxConcurrency)
        val responses =
            coroutineScope {
                chunks
                    .map { (chunkText, _) ->
                        async {
                            semaphore.withPermit {
                                translator.translate(chunkText, targetLanguage, sourceLanguage)
                            }
                        }
                    }.awaitAll()
            }
        val translatedParts =
            chunks.mapIndexed { index, (_, delimiter) -> responses[index].translatedText to delimiter }
        val detectedLang = responses.firstNotNullOfOrNull { it.detectedSourceLanguage }

        val joined =
            translatedParts
                .dropLast(1)
                .joinToString("") { (text, delim) -> text + delim } +
                translatedParts.lastOrNull()?.first.orEmpty()

        val restored = restoreProtectedSpans(joined, protection.spans)
        val translatedText =
            retrySkippedSegments(
                restored,
                protection.segments,
                translator,
                targetLanguage,
                sourceLanguage,
                semaphore,
            )

        return TranslationResult(
            translatedText = translatedText,
            detectedSourceLanguage = detectedLang,
            provider = provider,
        )
    }

    private suspend fun retrySkippedSegments(
        restored: String,
        segments: List<RetrySegment>,
        translator: Translator,
        targetLanguage: String,
        sourceLanguage: String,
        semaphore: Semaphore,
    ): String {
        if (segments.isEmpty()) return restored
        val skipped =
            segments.filter { segment ->
                when (segment.kind) {
                    RetrySegment.Kind.SUMMARY -> {
                        restored.contains("ghs-details|${segment.encodedSummary}")
                    }

                    RetrySegment.Kind.LINK -> {
                        restored.contains("[${segment.text}](${segment.url})")
                    }

                    RetrySegment.Kind.HEADING -> {
                        val prefix = "${segment.hashes} "
                        Regex(
                            "^" + Regex.escape(prefix + segment.text) + "$",
                            RegexOption.MULTILINE,
                        ).containsMatchIn(restored)
                    }
                }
            }
        if (skipped.isEmpty()) return restored
        val translated = translateSegments(skipped, translator, targetLanguage, sourceLanguage, semaphore)
        var result = restored
        val ordered =
            skipped.withIndex().sortedBy { (_, segment) ->
                when (segment.kind) {
                    RetrySegment.Kind.SUMMARY -> 0
                    RetrySegment.Kind.HEADING -> 1
                    RetrySegment.Kind.LINK -> 2
                }
            }
        for ((index, segment) in ordered) {
            val translatedText = translated[index]
            if (translatedText.isBlank() || translatedText == segment.text || translatedText.contains("\n")) continue
            result =
                when (segment.kind) {
                    RetrySegment.Kind.SUMMARY -> {
                        val encodedTranslated = encodeDetailsSummary(translatedText)
                        result.replace(
                            "ghs-details|${segment.encodedSummary}",
                            "ghs-details|$encodedTranslated",
                        )
                    }

                    RetrySegment.Kind.LINK -> {
                        result.replace("[${segment.text}](${segment.url})", "[$translatedText](${segment.url})")
                    }

                    RetrySegment.Kind.HEADING -> {
                        val prefix = "${segment.hashes} "
                        val pattern =
                            Regex(
                                "^" + Regex.escape(prefix + segment.text) + "$",
                                RegexOption.MULTILINE,
                            )
                        pattern.replace(result, Regex.escapeReplacement(prefix + translatedText))
                    }
                }
        }
        return result
    }

    private suspend fun translateSegments(
        segments: List<RetrySegment>,
        translator: Translator,
        targetLanguage: String,
        sourceLanguage: String,
        semaphore: Semaphore,
    ): List<String> {
        val batches = mutableListOf<List<RetrySegment>>()
        var current = mutableListOf<RetrySegment>()
        var currentLength = 0
        for (segment in segments) {
            if (current.isNotEmpty() && currentLength + 1 + segment.text.length > translator.maxChunkSize) {
                batches += current
                current = mutableListOf()
                currentLength = 0
            }
            current += segment
            currentLength += segment.text.length + 1
        }
        if (current.isNotEmpty()) batches += current

        val batchTranslations =
            coroutineScope {
                batches
                    .map { batch ->
                        async {
                            semaphore.withPermit {
                                translateOne(
                                    batch.joinToString("\n") { it.text },
                                    translator,
                                    targetLanguage,
                                    sourceLanguage,
                                )
                            }
                        }
                    }.awaitAll()
            }

        val results = Array(segments.size) { segments[it].text }
        val failedSegments = mutableListOf<Pair<Int, RetrySegment>>()
        var offset = 0
        batchTranslations.forEachIndexed { batchIndex, translatedText ->
            val batch = batches[batchIndex]
            val lines = translatedText?.trimEnd('\n')?.split("\n")
            if (lines != null && lines.size == batch.size) {
                lines.forEachIndexed { i, line -> results[offset + i] = line }
            } else {
                batch.forEachIndexed { i, segment -> failedSegments += (offset + i) to segment }
            }
            offset += batch.size
        }

        if (failedSegments.isNotEmpty()) {
            val individual =
                coroutineScope {
                    failedSegments
                        .map { (index, segment) ->
                            async {
                                semaphore.withPermit {
                                    index to translateOne(segment.text, translator, targetLanguage, sourceLanguage)
                                }
                            }
                        }.awaitAll()
                }
            individual.forEach { (index, translatedText) ->
                if (translatedText != null) results[index] = translatedText
            }
        }

        return results.toList()
    }

    private suspend fun translateOne(
        text: String,
        translator: Translator,
        targetLanguage: String,
        sourceLanguage: String,
    ): String? =
        try {
            translator.translate(text, targetLanguage, sourceLanguage).translatedText
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    private suspend fun orderedTranslators(): List<Pair<TranslationProvider, Translator>> {
        val selected = tweaksRepository.getTranslationProvider().first()
        if (tweaksRepository.getUseSelectedTranslationProviderOnly().first()) {
            return listOf(selected to resolveTranslator(selected))
        }
        return listOf(
            selected,
            TranslationProvider.BING,
            TranslationProvider.GOOGLE,
            TranslationProvider.LIBRE_TRANSLATE,
        ).distinct().map { it to resolveTranslator(it) }
    }

    private fun failureReason(
        provider: TranslationProvider,
        e: Exception,
    ): String {
        val name =
            when (provider) {
                TranslationProvider.BING -> "Bing"
                TranslationProvider.GOOGLE -> "Google"
                TranslationProvider.YOUDAO -> "Youdao"
                TranslationProvider.LIBRE_TRANSLATE -> "LibreTranslate"
                TranslationProvider.DEEPL -> "DeepL"
                TranslationProvider.MICROSOFT -> "Microsoft"
            }
        val message = e.message.orEmpty()
        val httpMatch = Regex("""HTTP (\d{3})(?:: (.*))?""").find(message)
        if (httpMatch != null) {
            val code = httpMatch.groupValues[1]
            val detail =
                httpMatch.groupValues
                    .getOrNull(2)
                    ?.replace(Regex("\\s+"), " ")
                    ?.trim()
                    ?.take(100)
                    ?.takeIf { it.isNotBlank() }
            return "$name HTTP $code" + (detail?.let { ": $it" } ?: "")
        }
        if (e is TranslationProviderNotConfiguredException) return "$name not configured"
        if ("config missing" in message) return "$name config parse failed"
        return "$name ${e::class.simpleName?.removeSuffix("Exception") ?: "failed"}"
    }

    private fun protectFromTranslation(text: String): TranslationProtection {
        val spans = mutableListOf<String>()
        var masked = text

        val summarySegments = mutableListOf<RetrySegment>()
        masked =
            Regex("(`{3,})ghs-details\\|([^\\n]*)\\n([\\s\\S]*?)\\n\\1", RegexOption.MULTILINE)
                .replace(masked) { match ->
                    val fence = match.groupValues[1]
                    val encodedSummary = match.groupValues[2]
                    val body = match.groupValues[3]
                    val decodedSummary = decodeDetailsSummary(encodedSummary)
                    if (decodedSummary.isNotBlank()) {
                        summarySegments +=
                            RetrySegment(
                                RetrySegment.Kind.SUMMARY,
                                decodedSummary,
                                encodedSummary = encodedSummary,
                            )
                    }
                    replaceWithMarker(spans, "$fence" + "ghs-details|$encodedSummary") +
                        "\n$body\n" +
                        replaceWithMarker(spans, fence)
                }

        masked =
            Regex("```[\\s\\S]*?```", RegexOption.MULTILINE).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        val segments = summarySegments + collectRetrySegments(masked)

        masked =
            Regex("<[^/!][a-zA-Z0-9]*[^>]*?/>").replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }
        masked =
            Regex(
                "<(a|img|picture|source|video|audio|svg)\\b[^>]*>[\\s\\S]*?</\\1>",
                RegexOption.IGNORE_CASE,
            ).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }
        masked =
            Regex("<img\\b[^>]*>", RegexOption.IGNORE_CASE).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        masked =
            Regex("\\]\\(([^)]+)\\)").replace(masked) { match ->
                val url = match.groupValues[1]
                "](" + replaceWithMarker(spans, url) + ")"
            }

        masked =
            Regex("https?://[^\\s<>\")]+").replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        masked =
            Regex(
                "\\[!(?:NOTE|TIP|IMPORTANT|WARNING|CAUTION)\\]",
                RegexOption.IGNORE_CASE,
            ).replace(masked) { match ->
                replaceWithMarker(spans, match.value)
            }

        return TranslationProtection(masked, spans, segments)
    }

    private fun collectRetrySegments(text: String): List<RetrySegment> {
        val segments = mutableListOf<RetrySegment>()
        Regex("(!?)\\[([^\\]]+)\\]\\(([^)]+)\\)").findAll(text).forEach { match ->
            if (match.groupValues[1].isEmpty()) {
                val linkText = match.groupValues[2]
                if (!linkText.contains("\n")) {
                    segments += RetrySegment(RetrySegment.Kind.LINK, linkText, url = match.groupValues[3])
                }
            }
        }
        Regex("^(#{1,6})\\s+(.+)$", RegexOption.MULTILINE).findAll(text).forEach { match ->
            val headingText = match.groupValues[2].trim()
            if (headingText.isNotEmpty() && !headingText.contains("⟦") && !headingText.contains("](")) {
                segments += RetrySegment(RetrySegment.Kind.HEADING, headingText, hashes = match.groupValues[1])
            }
        }
        return segments
    }

    private fun replaceWithMarker(
        spans: MutableList<String>,
        value: String,
    ): String {
        val idx = spans.size
        spans += value

        return "⟦TR_${idx}_END⟧"
    }

    private fun restoreProtectedSpans(
        translated: String,
        spans: List<String>,
    ): String {
        if (spans.isEmpty()) return translated
        var result = translated
        spans.forEachIndexed { i, original ->

            val pattern = Regex("⟦\\s*TR_\\s*${i}\\s*_END\\s*⟧")
            result = pattern.replaceFirst(result, Regex.escapeReplacement(original))
        }
        return result
    }

    private data class TranslationProtection(
        val maskedText: String,
        val spans: List<String>,
        val segments: List<RetrySegment>,
    )

    private data class RetrySegment(
        val kind: Kind,
        val text: String,
        val url: String? = null,
        val hashes: String? = null,
        val encodedSummary: String? = null,
    ) {
        enum class Kind {
            LINK,
            HEADING,
            SUMMARY,
        }
    }

    private fun decodeDetailsSummary(encoded: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < encoded.length) {
            val c = encoded[i]
            if (c == '%' && i + 2 < encoded.length) {
                val code = encoded.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    out.append(code.toChar())
                    i += 3
                    continue
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun encodeDetailsSummary(text: String): String {
        val out = StringBuilder()
        text.forEach { c ->
            if (c == '\n' || c == '\r' || c == '\t' || c == '`' || c == ' ' || c == '|') {
                out.append("%").append(
                    c.code
                        .toString(16)
                        .padStart(2, '0')
                        .uppercase(),
                )
            } else {
                out.append(c)
            }
        }
        return out.toString()
    }

    override fun getDeviceLanguageCode(): String = localizationManager.getPrimaryLanguageCode()

    private suspend fun resolveTranslator(provider: TranslationProvider): Translator =
        when (provider) {
            TranslationProvider.BING -> {
                bingTranslator
            }

            TranslationProvider.GOOGLE -> {
                googleTranslator
            }

            TranslationProvider.YOUDAO -> {
                val appKey = tweaksRepository.getYoudaoAppKey().first()
                val appSecret = tweaksRepository.getYoudaoAppSecret().first()
                YoudaoTranslator(
                    httpClient = { httpClient },
                    json = json,
                    appKey = appKey,
                    appSecret = appSecret,
                )
            }

            TranslationProvider.LIBRE_TRANSLATE -> {
                val configured = tweaksRepository.getLibreTranslateBaseUrl().first()
                val baseUrl = configured.takeIf { it.isNotBlank() } ?: LIBRE_TRANSLATE_DEFAULT_URL
                val apiKey = tweaksRepository.getLibreTranslateApiKey().first().takeIf { it.isNotBlank() }
                LibreTranslator(
                    httpClient = { httpClient },
                    json = json,
                    baseUrl = baseUrl,
                    apiKey = apiKey,
                )
            }

            TranslationProvider.DEEPL -> {
                val authKey = tweaksRepository.getDeeplAuthKey().first()
                DeeplTranslator(
                    httpClient = { httpClient },
                    json = json,
                    authKey = authKey,
                )
            }

            TranslationProvider.MICROSOFT -> {
                val key = tweaksRepository.getMicrosoftTranslatorKey().first()
                val region = tweaksRepository.getMicrosoftTranslatorRegion().first()
                MicrosoftTranslator(
                    httpClient = { httpClient },
                    json = json,
                    subscriptionKey = key,
                    subscriptionRegion = region,
                )
            }
        }

    private fun chunkText(
        text: String,
        maxChunkSize: Int,
    ): List<Pair<String, String>> {
        val paragraphs = text.split("\n\n")
        val chunks = mutableListOf<Pair<String, String>>()
        val currentChunk = StringBuilder()

        for (paragraph in paragraphs) {
            if (paragraph.length > maxChunkSize) {
                if (currentChunk.isNotEmpty()) {
                    chunks.add(Pair(currentChunk.toString(), "\n\n"))
                    currentChunk.clear()
                }
                chunkLargeParagraph(paragraph, chunks, maxChunkSize)
            } else if (currentChunk.length + paragraph.length + 2 > maxChunkSize) {
                chunks.add(Pair(currentChunk.toString(), "\n\n"))
                currentChunk.clear()
                currentChunk.append(paragraph)
            } else {
                if (currentChunk.isNotEmpty()) currentChunk.append("\n\n")
                currentChunk.append(paragraph)
            }
        }

        if (currentChunk.isNotEmpty()) {
            chunks.add(Pair(currentChunk.toString(), "\n\n"))
        }

        return chunks
    }

    private fun chunkLargeParagraph(
        paragraph: String,
        chunks: MutableList<Pair<String, String>>,
        maxChunkSize: Int,
    ) {
        val lines = paragraph.split("\n")
        val currentChunk = StringBuilder()

        for (line in lines) {
            if (line.length > maxChunkSize) {
                if (currentChunk.isNotEmpty()) {
                    chunks.add(Pair(currentChunk.toString(), "\n"))
                    currentChunk.clear()
                }
                var start = 0
                while (start < line.length) {
                    val end = minOf(start + maxChunkSize, line.length)
                    chunks.add(Pair(line.substring(start, end), ""))
                    start = end
                }
            } else if (currentChunk.length + line.length + 1 > maxChunkSize) {
                chunks.add(Pair(currentChunk.toString(), "\n"))
                currentChunk.clear()
                currentChunk.append(line)
            } else {
                if (currentChunk.isNotEmpty()) currentChunk.append("\n")
                currentChunk.append(line)
            }
        }

        if (currentChunk.isNotEmpty()) {
            chunks.add(Pair(currentChunk.toString(), "\n"))
        }
    }

    companion object {
        // GitHub pages are 20 backend items and popular repos repeat across
        // feed, home and search, so a small cache felt instant there.
        // AtomGit explore appends a hundred unique descriptions; 50 entries
        // evicted card translations before the detail page could reuse
        // them, forcing a fresh provider call. Short texts, so 500 entries
        // cost negligible memory and no extra requests.
        private const val MAX_CACHE_SIZE = 500
        private const val UNCHANGED_FALLBACK_MAX_CHARS = 120
        private const val FALLBACK_TIMEOUT_MS = 2_000L
        private const val CACHE_TTL_MS = 30 * 60 * 1000L

        // Bumped when cached results from older builds cannot be
        // trusted; entries under older namespaces are ignored and the
        // text retranslates once.
        private const val CACHE_NAMESPACE_VERSION = 2

        private const val LIBRE_TRANSLATE_DEFAULT_URL = "https://translate.disroot.org"
    }

    @OptIn(ExperimentalTime::class)
    private class CachedTranslation(
        val result: TranslationResult,
        private val timestamp: Long = Clock.System.now().toEpochMilliseconds(),
    ) {
        fun isExpired(): Boolean = Clock.System.now().toEpochMilliseconds() - timestamp > CACHE_TTL_MS
    }

    private data class CacheKey(
        val namespaceVersion: Int,
        val text: String,
        val targetLanguage: String,
        val sourceLanguage: String,
    )
}

// Same shared Han dominance rule as the detail chip, one definition
// in details domain util.
private fun isAlreadyChinese(
    text: String,
    targetLanguage: String,
): Boolean =
    targetLanguage.trim().lowercase().startsWith("zh") &&
        isChineseDominantText(text)

// A result for a Chinese target must actually contain Chinese when the
// original is not already Chinese dominant. Providers sometimes return
// a short phrase unchanged or near identical in English; accepting and
// caching that poisoned those exact texts, rendering English with a
// show original chip while every other card translated. Originals with
// no letters (code, numbers, links) and Chinese dominant originals
// pass, as do non Chinese targets.
internal fun isValidTranslation(
    original: String,
    translated: String,
    targetLanguage: String,
): Boolean {
    if (translated.isBlank()) return false
    if (!targetLanguage.trim().lowercase().startsWith("zh")) return true
    if (isAlreadyChinese(original, "zh")) return true
    val strippedOriginal =
        original
            .replace(Regex("(?s)```.*?```"), " ")
            .replace(Regex("`[^`]*`"), " ")
            .replace(Regex("https?://\\S+"), " ")
    if (strippedOriginal.none { it.isLetter() }) return true
    return translated.any { ch ->
        ch in '\u3400'..'\u4DBF' || ch in '\u4E00'..'\u9FFF' || ch in '\uF900'..'\uFAFF'
    }
}

// One fallback provider try is earned only by a short text whose
// original is not Chinese dominant; long texts and Chinese originals
// fail on the first invalid result instead of spending more requests.
internal fun shouldTryFallbackProvider(
    text: String,
    targetLanguage: String,
): Boolean =
    text.length <= 120 && !isAlreadyChinese(text, "zh") &&
        targetLanguage.trim().lowercase().startsWith("zh")

// Offline and rate limited failures repeat on every provider within
// the same call, so the provider loop stops at the first one.
internal fun isOfflineOrRateLimited(e: Exception): Boolean {
    val message = e.message.orEmpty()
    val name = e::class.simpleName.orEmpty()
    return "HTTP 429" in message ||
        "UnknownHost" in name || "UnknownHost" in message ||
        "ConnectException" in name || "ConnectTimeout" in name ||
        "UnresolvedAddress" in name || "NoRouteToHost" in name
}
