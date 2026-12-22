package org.ankiquest.garmanki.sync

import org.ankiquest.garmanki.anki.AnkiBridge
import org.ankiquest.garmanki.anki.ProviderChanged
import org.ankiquest.garmanki.ciq.CiqLink
import org.ankiquest.garmanki.ciq.PushStatus
import org.ankiquest.garmanki.ciq.StatePayload
import org.ankiquest.garmanki.ciq.WatchCard
import org.ankiquest.garmanki.ciq.WatchDeck
import org.ankiquest.garmanki.ciq.WatchMessage
import org.ankiquest.garmanki.data.HtmlToText
import org.ankiquest.garmanki.data.Stats
import org.ankiquest.garmanki.data.SyncPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.util.Base64

const val FLAG_TAG = "garmanki-flag"
const val DELETE_TAG = "garmanki-delete"

/**
 * Orchestrates AnkiDroid ↔ watch flows (SCHEMA.md §7): building/pushing
 * state, replaying answer batches, keeping the replay log for stats.
 */
class SyncEngine(
    private val anki: AnkiBridge,
    private val ciq: CiqLink,
    private val prefs: SyncPrefs,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    sealed interface ReplayBlock {
        data class WaitingFor(val label: String) : ReplayBlock
        data object UnknownOrigin : ReplayBlock
    }

    data class UiState(
        val busy: Boolean = false,
        val lastPush: PushStatus? = null,
        val skipped: Int = 0,
        val lastApplied: Pair<Int, Int>? = null, // applied to stale
        val replayBlock: ReplayBlock? = null,
    )

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val lock = Mutex()

    /** Held for a whole replay: the watch and the phone's own retry must not apply one batch twice. */
    private val replayLock = Mutex()

    /** The last batch cut short, for a retry without the watch. Lost with the process; the watch resends it. */
    private var heldBatch: WatchMessage.Answers? = null

    fun start() {
        scope.launch {
            ciq.messages.collect { m ->
                when (m) {
                    is WatchMessage.Hello -> onHello(m)
                    is WatchMessage.Answers -> applyAnswers(m)
                }
            }
        }
    }

    suspend fun onHello(h: WatchMessage.Hello) {
        // A watch with queued answers flushes them right after hello and
        // applyAnswers ends with a fresh push — don't race it with our own.
        if (h.pend > 0) return
        val s = prefs.snapshot()
        if (h.rev != s.lastRev) {
            pushState()
        }
    }

    suspend fun pushState(): Boolean = lock.withLock {
        _ui.value = _ui.value.copy(busy = true)
        try {
            val s = prefs.snapshot()
            val source = anki.sourceId() ?: return@withLock false
            val chosen = anki.listDecks(source)
                .filter { s.selectedDecks.contains(it.id.toString()) }
                .take(8)
            val decks = mutableListOf<WatchDeck>()
            val cards = mutableListOf<WatchCard>()
            var skipped = 0
            chosen.forEachIndexed { idx, d ->
                decks.add(WatchDeck(idx, d.id.toString(), d.name, d.new, d.learn, d.review))
                for (due in anki.dueCards(source, d.id, s.cardLimit)) {
                    val qa = anki.cardQA(source, due.noteId, due.ord)
                    if (qa == null) {
                        skipped++
                        continue
                    }
                    val front = HtmlToText.clean(qa.questionHtml)
                    if (front.isEmpty()) {
                        skipped++
                        continue
                    }
                    cards.add(
                        WatchCard(
                            cid = cardId(source, due.noteId, due.ord),
                            nid = due.noteId.toString(),
                            ord = due.ord,
                            deckIdx = idx,
                            front = front,
                            back = HtmlToText.clean(qa.answerHtml),
                            nextTimes = due.nextTimes,
                        )
                    )
                }
            }
            val today = epochDay()
            val rev = s.lastRev + 1
            val chunks = StatePayload.buildChunks(
                decks, cards,
                doneToday = Stats.doneToday(s.replayLog, today),
                streak = Stats.streak(s.replayLog, today),
                rev = rev,
                // Full watch-UI config on every push — sticky watch-side (§8).
                cfg = mapOf(
                    "am" to s.actionMap,
                    "ca" to s.cardActions.toList(),
                    "gr" to s.guideReset,
                    "tm" to s.tickMode,
                ),
            )
            // A switch during the last read must not publish the old queue as the new one.
            if (anki.sourceId() != source) {
                return@withLock false
            }
            val result = ciq.push(chunks, rev)
            if (result is PushStatus.Done) {
                prefs.setLastRev(rev)
                prefs.setLastGarminSyncMs(clock())
            }
            _ui.value = _ui.value.copy(busy = false, lastPush = result, skipped = skipped)
            result is PushStatus.Done
        } catch (_: ProviderChanged) {
            false
        } finally {
            if (_ui.value.busy) {
                _ui.value = _ui.value.copy(busy = false)
            }
        }
    }

    /** Whether reviews wait for the selected app, so choosing another one must ask first (SCHEMA.md §3). */
    suspend fun waitsForSelected(): Boolean {
        val s = prefs.snapshot()
        return s.partialBatch != 0 && !s.partialDiscarded && s.partialSource != null &&
            s.partialSource == anki.sourceId()
    }

    /** Replays the waiting batch to the selected app now. Returns whether nothing waits any more. */
    suspend fun sendWaiting(): Boolean {
        heldBatch?.let { applyAnswers(it) }
        return prefs.snapshot().partialBatch == 0
    }

    /**
     * Gives up the waiting reviews that are not for the selected app. If the
     * batch is no longer at hand, this happens when the watch resends it.
     */
    suspend fun discardWaiting() {
        replayLock.withLock {
            if (prefs.snapshot().partialBatch == 0) {
                return
            }
            prefs.discardPartialBatch()
            _ui.value = _ui.value.copy(replayBlock = null)
        }
        heldBatch?.let { applyAnswers(it) }
    }

    suspend fun applyAnswers(a: WatchMessage.Answers) = replayLock.withLock { replay(a) }

    private suspend fun replay(a: WatchMessage.Answers) {
        val s = prefs.snapshot()
        val rows = a.ans + a.act
        // Legacy rows use nid:ord and retain their old selected-app behavior. Reject
        // malformed IDs before acknowledging duplicate delivery.
        if (rows.any { row ->
                val cid = row.getOrNull(0) as? String ?: return@any true
                val nid = asLong(row.getOrNull(1)) ?: return@any true
                val ord = asInt(row.getOrNull(2)) ?: return@any true
                !BOUND_CID.matches(cid) && cid != legacyCardId(nid, ord)
            }
        ) {
            return
        }
        if (a.batch == s.lastAppliedBatch) {
            // Duplicate delivery (lost ack) — re-ack, never re-apply (SCHEMA.md §3).
            sendAck(a.batch, applied = 0, stale = 0)
            return
        }
        val resumed = s.partialBatch == a.batch
        val handled = if (resumed) s.partialRows else 0
        val discarded = resumed && s.partialDiscarded
        var answersApplied = 0
        var applied = 0
        var stale = 0
        var lastSource: String? = null
        for (i in handled until rows.size) {
            val row = rows[i]
            val source = anki.sourceId()
            val nid = asLong(row.getOrNull(1))
            val ord = asInt(row.getOrNull(2))
            // Discarded by the user: only the selected app's own rows are still applied.
            if (discarded && source != null && nid != null && ord != null &&
                row.getOrNull(0) != cardId(source, nid, ord)
            ) {
                stale++
                continue
            }
            if (source == null || nid == null || ord == null ||
                (row.getOrNull(0) != cardId(source, nid, ord) &&
                    row.getOrNull(0) != legacyCardId(nid, ord))
            ) {
                // A different collection (or an unidentified row) is not a stale card.
                markReplayBlocked(row)
                holdBatch(a, i, answersApplied)
                return
            }

            val result = runCatching {
                if (i < a.ans.size) {
                    applyAnswer(source, row)
                } else {
                    applyAction(source, row)
                }
            }
            if (result.getOrDefault(false)) {
                applied++
                if (i < a.ans.size) {
                    answersApplied++
                }
            } else if (result.exceptionOrNull() !is ProviderChanged && anki.reachable(source)) {
                stale++
            } else {
                // Not acknowledged, so the watch keeps the batch and resends it (SCHEMA.md §3).
                if (result.exceptionOrNull() is ProviderChanged || anki.sourceId() != source) {
                    markReplayBlocked(row)
                }
                holdBatch(a, i, answersApplied)
                return
            }
            lastSource = source
        }
        prefs.recordReplays(answersApplied, epochDay())
        prefs.setLastAppliedBatch(a.batch)
        // A reinstalled watch app starts its batch ids over: never skip rows of a new batch.
        if (s.partialBatch != 0) {
            prefs.clearPartialBatch()
        }
        heldBatch = null
        _ui.value = _ui.value.copy(lastApplied = applied to stale, replayBlock = null)
        sendAck(a.batch, applied, stale)

        pushState() // hand the watch a fresh queue right away

        val now = clock()
        if (lastSource != null && now - s.lastAnkiSyncMs > SYNC_MIN_INTERVAL_MS) {
            if (runCatching { anki.requestSync(lastSource) }.isSuccess) {
                prefs.setLastAnkiSyncMs(now)
            }
        }
    }

    /** Remembers where the batch stopped and which app its next row waits for. */
    private suspend fun holdBatch(a: WatchMessage.Answers, handled: Int, answersApplied: Int) {
        prefs.recordReplays(answersApplied, epochDay())
        val row = (a.ans + a.act)[handled]
        // A legacy row names no app: it waits for the selected one.
        val waitsFor = if (BOUND_CID.matches(row[0] as String)) originOf(row)?.key else anki.sourceId()
        prefs.setPartialBatch(a.batch, handled, waitsFor)
        heldBatch = a
    }

    /** The installed app a row belongs to, from public package metadata, never its collection. */
    private fun originOf(row: List<Any?>): Map.Entry<String, String>? {
        val nid = asLong(row.getOrNull(1)) ?: return null
        val ord = asInt(row.getOrNull(2)) ?: return null
        return runCatching {
            anki.sourceLabels().entries.firstOrNull { (source, _) -> cardId(source, nid, ord) == row[0] }
        }.getOrNull()
    }

    private fun markReplayBlocked(row: List<Any?>) {
        val label = originOf(row)?.value
        _ui.value = _ui.value.copy(replayBlock = label?.let { ReplayBlock.WaitingFor(it) } ?: ReplayBlock.UnknownOrigin)
    }

    private fun applyAnswer(source: String, row: List<Any?>): Boolean {
        val nid = asLong(row.getOrNull(1)) ?: return false
        val ord = asInt(row.getOrNull(2)) ?: return false
        val ease = asInt(row.getOrNull(3))?.coerceIn(1, 4) ?: return false
        val timeMs = (asLong(row.getOrNull(4)) ?: 0L).coerceIn(0L, 60_000L)
        return anki.answerCard(source, nid, ord, ease, timeMs)
    }

    private fun applyAction(source: String, row: List<Any?>): Boolean {
        val nid = asLong(row.getOrNull(1)) ?: return false
        val ord = asInt(row.getOrNull(2)) ?: return false
        val action = row.getOrNull(3) as? String ?: return false
        return applyAction(source, nid, ord, action)
    }

    private fun applyAction(source: String, nid: Long, ord: Int, action: String): Boolean = when (action) {
        "susp" -> anki.suspendCard(source, nid, ord)
        "bury" -> anki.buryCard(source, nid, ord)
        "flag" -> anki.addTag(source, nid, FLAG_TAG)
        // Soft delete (DECYZJE.md D4): out of rotation now, hard-deleted by
        // the user in Anki via the tag filter.
        "del" -> anki.suspendCard(source, nid, ord) && anki.addTag(source, nid, DELETE_TAG)
        else -> false
    }

    private fun sendAck(batch: Int, applied: Int, stale: Int) {
        ciq.send(
            mapOf(
                "p" to 1, "t" to "aa", "batch" to batch,
                "ok" to true, "applied" to applied, "stale" to stale,
            )
        )
    }

    private fun epochDay(): Long = clock() / 86_400_000L

    private companion object {
        const val SYNC_MIN_INTERVAL_MS = 5 * 60_000L

        // Fixed-size 128-bit SHA-256 prefix, Base64URL without padding. A legacy nid:ord
        // cannot match it; the watch never interprets the opaque CID.
        val BOUND_CID = Regex("[A-Za-z0-9_-]{22}")

        fun legacyCardId(nid: Long, ord: Int): String = "$nid:$ord"

        fun cardId(source: String, nid: Long, ord: Int): String {
            val full = MessageDigest.getInstance("SHA-256")
                .digest("$source:$nid:$ord".toByteArray(Charsets.UTF_8))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(full.copyOf(16))
        }

        fun asInt(v: Any?): Int? = (v as? Number)?.toInt()

        fun asLong(v: Any?): Long? = when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }
    }
}
