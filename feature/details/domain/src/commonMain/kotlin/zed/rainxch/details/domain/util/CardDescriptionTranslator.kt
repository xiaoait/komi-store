package zed.rainxch.details.domain.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import zed.rainxch.core.domain.logging.KomiStoreLogger
import zed.rainxch.core.domain.repository.TweaksRepository
import zed.rainxch.details.domain.repository.TranslationRepository

// One shared card description translation path for every list surface and
// every platform. GitHub, GitLab, AtomGit, Gitee and Forgejo cards differ
// only in how their descriptions arrive; translation itself never branches
// on source host. Before this, seven ViewModels each carried a copy of
// the queue, overlay maps, target resolution and setting observer, and
// fixes landed on one copy at a time, which is how appended AtomGit cards
// stayed English while GitHub cards translated.
//
// The surface supplies its current cards as id to description pairs and an
// apply callback that rewrites its list through translatedFor. Everything
// else lives here: pending computation, identical text dedupe, the worker
// queue, per text retry with backoff, the auto translate setting observer
// with the settled read cross check, and restoring originals when the
// user turns auto translate off.
class CardDescriptionTranslator(
    private val scope: CoroutineScope,
    private val surface: String,
    private val tweaksRepository: TweaksRepository,
    private val translationRepository: TranslationRepository,
    private val logger: KomiStoreLogger,
    private val cards: () -> List<Pair<Long, String?>>,
    private val apply: () -> Unit,
) {
    private val translatedById = mutableMapOf<Long, String>()

    // Same repo can reappear under a different record id when platform
    // results merge, so the overlay also keys by description text.
    private val translatedByText = mutableMapOf<String, String>()
    private val originalById = mutableMapOf<Long, String>()
    private val queue = ArrayDeque<QueuedText>()
    private val queuedTexts = mutableSetOf<String>()
    private val attemptsByText = mutableMapOf<String, Int>()
    private var workerJob: Job? = null

    val translatedCount: Int get() = translatedById.size
    val hasTranslations: Boolean get() = translatedById.isNotEmpty()

    // Overlay for one card. Every writer that puts cards into state runs
    // descriptions through here synchronously, so a merge or append
    // carrying original descriptions can never flip a translated card
    // back while waiting for the next translation to reapply.
    fun translatedFor(
        id: Long,
        description: String?,
    ): String? = translatedById[id] ?: description?.let { translatedByText[it] } ?: description

    // Original text for restore when auto translate turns off. Surfaces
    // whose apply callback already falls back to the stored original do
    // not need this; search restores explicitly.
    fun originalFor(id: Long): String? = originalById[id]

    fun observeSetting() {
        scope.launch {
            tweaksRepository.getAutoTranslateEnabled().distinctUntilChanged().collect { rawEnabled ->
                // The encrypted store can emit the unsettled default false
                // before loading, and the safe flow wrapper emits the
                // default on error. Either one read as the user turning
                // auto translate off, restored originals and cleared the
                // translation map, so translated cards flipped back to
                // English and stayed there. Verify a false emission
                // against the settled one shot read before restoring.
                val enabled = rawEnabled || tweaksRepository.getAutoTranslateEnabledValue()
                if (enabled) {
                    translateVisible()
                } else {
                    workerJob?.cancel()
                    queue.clear()
                    queuedTexts.clear()
                    attemptsByText.clear()
                    if (translatedById.isNotEmpty()) {
                        translatedById.clear()
                        translatedByText.clear()
                        apply()
                    }
                }
            }
        }
    }

    // Enqueue on every trigger instead of coalescing behind an in flight
    // pass. GitHub search feels fast partly because each 20 item backend
    // page is the whole pending set the user is looking at. Appended
    // pages from other platforms enqueue at the front in list order,
    // newest page first, instead of behind cards already scrolled past.
    fun translateVisible(newestFirst: Boolean = false) {
        scope.launch { enqueueVisible(newestFirst) }
    }

    private suspend fun enqueueVisible(newestFirst: Boolean) {
        val target = autoTranslateTarget() ?: return
        // A re-search merge restores original descriptions while the
        // translation map still holds them; reapply before pending is
        // computed or those cards stay untranslated forever.
        if (translatedById.isNotEmpty()) apply()
        val pending =
            cards().filter { (id, description) ->
                !description.isNullOrBlank() &&
                    id !in translatedById &&
                    description !in translatedByText
            }
        pending.forEach { (id, text) -> originalById.putIfAbsent(id, text.orEmpty()) }
        val fresh =
            pending
                .groupBy { it.second.orEmpty() }
                .filter { (text, _) -> text !in translatedByText && queuedTexts.add(text) }
                .map { (text, ids) ->
                    QueuedText(
                        text = text,
                        targetLanguage = target,
                        repoIds = ids.map { it.first },
                    )
                }
        if (newestFirst) {
            fresh.asReversed().forEach { queue.addFirst(it) }
        } else {
            fresh.forEach { queue.addLast(it) }
        }
        logger.debug(
            "CardTranslate: surface=$surface pending=${pending.size} " +
                "enqueued=${fresh.size} queue=${queue.size}",
        )
        startWorkers()
    }

    private fun startWorkers() {
        if (workerJob?.isActive == true || queue.isEmpty()) return
        workerJob =
            scope.launch {
                repeat(MAX_CONCURRENT_TRANSLATIONS) {
                    launch { worker() }
                }
            }
    }

    private suspend fun worker() {
        while (true) {
            val item = queue.removeFirstOrNull() ?: return
            val attempt = translateOne(item.text, item.targetLanguage)
            queuedTexts.remove(item.text)
            val result = attempt.text
            if (result != null) {
                attemptsByText.remove(item.text)
                item.repoIds.forEach { id -> translatedById[id] = result }
                if (item.text != result) translatedByText[item.text] = result
                apply()
                logger.debug(
                    "CardTranslate: surface=$surface writer=translateCard " +
                        "pending=${queue.size} translated=${translatedById.size}",
                )
            } else {
                val attempts = (attemptsByText[item.text] ?: 0) + 1
                attemptsByText[item.text] = attempts
                logger.debug(
                    "CardTranslate: surface=$surface writer=translateFailed " +
                        "attempt=$attempts rateLimited=${attempt.rateLimited} " +
                        "pending=${queue.size}",
                )
                if (attempts <= MAX_FAILURE_RETRIES) scheduleRetry(item, attempts)
                // A rate limited provider does not improve under eight
                // workers hammering it, so this worker pauses briefly
                // while the retry backoff covers the failed text.
                if (attempt.rateLimited && queue.isNotEmpty()) delay(RETRY_BASE_MS)
            }
        }
    }

    private fun scheduleRetry(
        item: QueuedText,
        attempt: Int,
    ) {
        scope.launch {
            delay(RETRY_BASE_MS * attempt)
            if (!tweaksRepository.getAutoTranslateEnabledValue()) return@launch
            if (item.text in translatedByText) return@launch
            if (!queuedTexts.add(item.text)) return@launch
            val currentIds =
                originalById.entries
                    .filter { it.value == item.text }
                    .map { it.key }
            queue.addLast(item.copy(repoIds = (item.repoIds + currentIds).distinct()))
            startWorkers()
        }
    }

    private suspend fun translateOne(
        text: String,
        targetLanguage: String,
    ): Attempt =
        try {
            val result =
                withTimeoutOrNull(CARD_TIMEOUT_MS) {
                    translationRepository
                        .translate(
                            text = text,
                            targetLanguage = targetLanguage,
                            skipSameLanguage = true,
                        ).translatedText
                }
            Attempt(text = result, rateLimited = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Description translation failed for one card: ${e.message}")
            Attempt(
                text = null,
                rateLimited =
                    e.message?.contains("429") == true ||
                        e.message?.contains("rate", ignoreCase = true) == true,
            )
        }

    private suspend fun autoTranslateTarget(): String? =
        try {
            if (!tweaksRepository.getAutoTranslateEnabledValue()) {
                null
            } else {
                sequenceOf(
                    tweaksRepository.getAutoTranslateTargetLangValue(),
                    tweaksRepository.getAppLanguageValue(),
                    translationRepository.getDeviceLanguageCode(),
                ).mapNotNull { it?.trim() }
                    .firstOrNull { it.isNotEmpty() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logger.debug("Description auto-translate skipped: could not read the settings (${t.message})")
            null
        }

    private data class QueuedText(
        val text: String,
        val targetLanguage: String,
        val repoIds: List<Long>,
    )

    private data class Attempt(
        val text: String?,
        val rateLimited: Boolean,
    )

    private companion object {
        const val MAX_CONCURRENT_TRANSLATIONS = 8
        const val MAX_FAILURE_RETRIES = 3
        const val CARD_TIMEOUT_MS = 8_000L
        const val RETRY_BASE_MS = 5_000L
    }
}
