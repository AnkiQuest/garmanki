package org.ankiquest.garmanki

import org.ankiquest.garmanki.anki.AnkiBridge
import org.ankiquest.garmanki.anki.AnkiDeck
import org.ankiquest.garmanki.anki.CardQA
import org.ankiquest.garmanki.anki.DueCard
import org.ankiquest.garmanki.anki.ProviderChanged
import org.ankiquest.garmanki.ciq.CiqLink
import org.ankiquest.garmanki.ciq.PushStatus
import org.ankiquest.garmanki.ciq.WatchMessage
import org.ankiquest.garmanki.data.Settings
import org.ankiquest.garmanki.data.SettingsStore
import org.ankiquest.garmanki.data.SyncPrefs
import org.ankiquest.garmanki.sync.DELETE_TAG
import org.ankiquest.garmanki.sync.FLAG_TAG
import org.ankiquest.garmanki.sync.SyncEngine
import org.ankiquest.garmanki.sync.SyncEngine.WaitingResult
import org.ankiquest.garmanki.ui.waitingRefusal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeAnki : AnkiBridge {
    val answered = mutableListOf<Triple<Long, Int, Int>>()
    val suspended = mutableListOf<Pair<Long, Int>>()
    val buried = mutableListOf<Pair<Long, Int>>()
    val tags = mutableListOf<Pair<Long, String>>()
    var syncRequests = 0
    var failAnswers = false

    // Two selectable providers deliberately expose identical deck/note/card IDs.
    var source = "A"
    var sourceLabels = mapOf("A" to "App A", "B" to "App B")
    val answerSources = mutableListOf<String>()
    val tagSources = mutableListOf<String>()
    var afterAnswer: (() -> Unit)? = null
    var afterDeckRead: (() -> Unit)? = null
    var afterSuspend: (() -> Unit)? = null

    /** Answers it saves before the app stops responding, as when its permission is revoked. */
    var answersUntilGone = Int.MAX_VALUE

    override fun sourceId() = source
    override fun sourceLabels() = sourceLabels
    private fun checkSource(expected: String) {
        if (source != expected) {
            throw ProviderChanged()
        }
    }

    override fun available() = true
    override fun hasPermission() = true
    override fun reachable(source: String) = this.source == source && answersUntilGone > 0
    override fun listDecks(source: String): List<AnkiDeck> {
        checkSource(source)
        val decks = listOf(AnkiDeck(1L, "Deck", 1, 1, 1, false))
        afterDeckRead?.invoke()
        return decks
    }
    override fun dueCards(source: String, deckId: Long, limit: Int): List<DueCard> {
        checkSource(source)
        return listOf(DueCard(100L, 0, 4, listOf("<1 min", "10 min", "3 d", "4 d")))
    }
    override fun cardQA(source: String, noteId: Long, ord: Int): CardQA {
        checkSource(source)
        return CardQA("<b>front</b>", "back")
    }
    override fun answerCard(source: String, noteId: Long, ord: Int, ease: Int, timeTakenMs: Long): Boolean {
        checkSource(source)
        if (failAnswers) return false
        if (answersUntilGone == 0) throw SecurityException("permission revoked")
        answersUntilGone--
        answered.add(Triple(noteId, ord, ease))
        answerSources.add(source)
        afterAnswer?.invoke()
        return true
    }
    override fun suspendCard(source: String, noteId: Long, ord: Int): Boolean {
        checkSource(source)
        suspended.add(noteId to ord)
        afterSuspend?.invoke()
        return true
    }
    override fun buryCard(source: String, noteId: Long, ord: Int): Boolean {
        checkSource(source)
        buried.add(noteId to ord); return true
    }
    override fun addTag(source: String, noteId: Long, tag: String): Boolean {
        checkSource(source)
        tags.add(noteId to tag)
        tagSources.add(source)
        return true
    }
    override fun requestSync(source: String) {
        checkSource(source)
        syncRequests++
    }
}

private class FakeCiq : CiqLink {
    override val messages: SharedFlow<WatchMessage> = MutableSharedFlow()
    val pushes = mutableListOf<Pair<List<Map<String, Any?>>, Int>>()
    val sent = mutableListOf<Map<String, Any?>>()

    override suspend fun push(chunks: List<Map<String, Any?>>, rev: Int): PushStatus {
        pushes.add(chunks to rev)
        return PushStatus.Done(rev)
    }

    override fun send(message: Map<String, Any?>) {
        sent.add(message)
    }
}

private class FakePrefs(
    var settings: Settings = Settings(
        selectedDecks = setOf("1"),
        cardLimit = 100,
        lastRev = 0,
        lastAppliedBatch = 0,
        replayLog = emptyMap(),
        lastAnkiSyncMs = 0L,
    ),
) : SyncPrefs {
    val replays = mutableListOf<Pair<Int, Long>>()

    /** Runs while a replay is saved, after its answers reached the app. */
    var whileSaving: suspend () -> Unit = {}

    override suspend fun snapshot() = settings
    override suspend fun setLastRev(rev: Int) { settings = settings.copy(lastRev = rev) }
    override suspend fun setLastAppliedBatch(batch: Int) {
        settings = settings.copy(lastAppliedBatch = batch)
    }
    override suspend fun setPartialBatch(batch: Int, rows: Int, source: String?, digest: String) {
        val discarded = settings.partialDiscarded && settings.partialBatch == batch &&
            settings.partialSource == source && settings.partialDigest == digest
        settings = settings.copy(
            partialBatch = batch, partialRows = rows, partialSource = source, partialDigest = digest,
            partialDiscarded = discarded,
        )
    }
    override suspend fun discardPartialBatch() {
        settings = settings.copy(partialDiscarded = true)
    }
    override suspend fun clearPartialBatch() {
        settings = settings.copy(
            partialBatch = 0, partialRows = 0, partialSource = null, partialDigest = null, partialDiscarded = false,
        )
    }
    override suspend fun recordReplays(count: Int, epochDay: Long) {
        whileSaving()
        if (count > 0) replays.add(count to epochDay)
    }
    override suspend fun setLastAnkiSyncMs(ms: Long) {
        settings = settings.copy(lastAnkiSyncMs = ms)
    }
    override suspend fun setLastGarminSyncMs(ms: Long) {
        settings = settings.copy(lastGarminSyncMs = ms)
    }
}

class SyncEngineTest {

    // SHA-256 prefix of "A:100:0", "A:200:0" and "C:300:0", in Base64URL.
    private companion object {
        const val CID_100 = "FHDXy1dErHgsuWV10z_JmQ"
        const val CID_200 = "pnI2YHaW7xXRnCt09JnCgA"
        const val CID_300_C = "yQqj4cmnyyXYGnQDt_s1ZQ"
    }

    private fun answers(batch: Int) = WatchMessage.Answers(
        batch = batch,
        ans = listOf(listOf(CID_100, "100", 0, 3, 4000, 1_700_000_000)),
        act = listOf(listOf(CID_100, "100", 0, "flag")),
    )

    // The watch sends the same opaque CID, note ID and ordinal it received.
    private fun sentCard(ciq: FakeCiq): List<*> =
        ((ciq.pushes.last().first.first()["cards"] as List<*>).first() as List<*>)

    private fun answersForCard(card: List<*>, batch: Int) = WatchMessage.Answers(
        batch = batch,
        ans = listOf(listOf(card[0], card[1], card[2], 3, 4000, 0)),
        act = listOf(listOf(card[0], card[1], card[2], "flag")),
    )

    @Test
    fun `old watch rows stay with their provider after restart and provider switch`() = runTest {
        val anki = FakeAnki()
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val original = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        assertTrue(original.pushState())
        val pending = answersForCard(sentCard(ciq), batch = 5)

        // The watch's frozen batch still contains A's card while the phone now selects B.
        anki.source = "B"
        val restarted = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        assertTrue(restarted.pushState())
        restarted.applyAnswers(pending)

        assertTrue(anki.answered.isEmpty())
        assertTrue(anki.tags.isEmpty())
        assertTrue(ciq.sent.none { it["ok"] == true })
        assertEquals(0, prefs.settings.lastAppliedBatch)

        anki.source = "A"
        restarted.applyAnswers(pending)
        assertEquals(listOf("A"), anki.answerSources)
        assertEquals(listOf("A"), anki.tagSources)
        assertEquals(5, prefs.settings.lastAppliedBatch)
        assertEquals(1, ciq.sent.count { it["ok"] == true })
    }

    @Test
    fun `provider change mid batch leaves later rows queued`() = runTest {
        val anki = FakeAnki()
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        assertTrue(engine.pushState())
        val pending = answersForCard(sentCard(ciq), batch = 5)
        anki.afterAnswer = { anki.source = "B" }

        engine.applyAnswers(pending)

        assertEquals(listOf("A"), anki.answerSources)
        assertTrue(anki.tagSources.isEmpty())
        assertTrue(ciq.sent.none { it["ok"] == true })
        assertEquals(0, prefs.settings.lastAppliedBatch)
        assertEquals(1, prefs.settings.partialRows)

        anki.source = "A"
        anki.afterAnswer = null
        engine.applyAnswers(pending)
        assertEquals(listOf("A"), anki.answerSources)
        assertEquals(listOf("A"), anki.tagSources)
        assertEquals(5, prefs.settings.lastAppliedBatch)
        assertEquals(1, ciq.sent.count { it["ok"] == true })
    }

    @Test
    fun `card identity distinguishes equal note IDs from different providers`() = runTest {
        val anki = FakeAnki()
        val ciq = FakeCiq()
        val engine = SyncEngine(anki, ciq, FakePrefs(), this, clock = { 1_000_000L })
        assertTrue(engine.pushState())
        val cardA = sentCard(ciq)

        anki.source = "B"
        assertTrue(engine.pushState())
        val cardB = sentCard(ciq)

        assertEquals(cardA[1], cardB[1])
        assertEquals(cardA[2], cardB[2])
        assertTrue(cardA[0] != cardB[0])
    }

    @Test
    fun `legacy rows apply once to the currently selected app`() = runTest {
        val anki = FakeAnki().apply { source = "B" }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        val legacy = WatchMessage.Answers(
            5, ans = listOf(listOf("100:0", "100", 0, 3, 4000, 0)),
            act = listOf(listOf("100:0", "100", 0, "flag")),
        )

        engine.applyAnswers(legacy)
        engine.applyAnswers(legacy)

        assertEquals(listOf("B"), anki.answerSources)
        assertEquals(listOf("B"), anki.tagSources)
        assertEquals(2, ciq.sent.size)
        assertEquals(0, ciq.sent.last()["applied"])
        assertEquals(5, prefs.settings.lastAppliedBatch)
    }

    @Test
    fun `malformed legacy identity cannot be replayed`() = runTest {
        val anki = FakeAnki()
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this)
        engine.applyAnswers(WatchMessage.Answers(
            5, ans = listOf(listOf("100:1", "100", 0, 3, 4000, 0)),
            act = emptyList(),
        ))

        assertTrue(anki.answered.isEmpty())
        assertTrue(ciq.sent.isEmpty())
        assertEquals(0, prefs.settings.lastAppliedBatch)
    }

    @Test
    fun `mismatch identifies the waiting app without acknowledging`() = runTest {
        val anki = FakeAnki()
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        val pending = answers(5)
        anki.source = "B"

        engine.applyAnswers(pending)

        assertEquals(SyncEngine.ReplayBlock.WaitingFor("App A"), engine.ui.value.replayBlock)
        assertTrue(anki.answered.isEmpty())
        assertTrue(ciq.sent.isEmpty())

        // A state push unrelated to replay must not hide the warning.
        assertTrue(engine.pushState())
        assertEquals(SyncEngine.ReplayBlock.WaitingFor("App A"), engine.ui.value.replayBlock)

        anki.source = "A"
        engine.applyAnswers(pending)
        assertEquals(null, engine.ui.value.replayBlock)
        assertTrue(anki.answered.isNotEmpty())
    }

    @Test
    fun `uninstalled origin remains pending with an explicit warning`() = runTest {
        val anki = FakeAnki().apply {
            source = "B"
            sourceLabels = mapOf("B" to "App B")
        }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this)

        engine.applyAnswers(answers(5))

        assertEquals(SyncEngine.ReplayBlock.UnknownOrigin, engine.ui.value.replayBlock)
        assertTrue(anki.answered.isEmpty())
        assertTrue(ciq.sent.isEmpty())
        assertEquals(0, prefs.settings.lastAppliedBatch)
    }

    @Test
    fun `reviews waiting for the selected app are sent before a switch`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        assertNull(engine.waitingForSelected())

        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!
        // The app still does not respond: nothing is lost and the question stays.
        assertEquals(WaitingResult.NOT_SENT, engine.sendWaiting(shown))
        assertNotNull(engine.waitingForSelected())
        assertTrue(ciq.sent.isEmpty())

        anki.answersUntilGone = Int.MAX_VALUE
        assertEquals(WaitingResult.DONE, engine.sendWaiting(shown))
        assertEquals(listOf("A"), anki.answerSources)
        assertEquals(5, ciq.sent.single()["batch"])
        assertNull(engine.waitingForSelected())
    }

    @Test
    fun `discarding while switching acks the batch without writing to either app`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!

        anki.source = "B"
        anki.answersUntilGone = Int.MAX_VALUE
        assertEquals(WaitingResult.DONE, engine.discardWaiting(shown))

        assertTrue(anki.answered.isEmpty())
        assertTrue(anki.tags.isEmpty())
        val ack = ciq.sent.single()
        assertEquals(true, ack["ok"])
        assertEquals(0, ack["applied"])
        assertEquals(2, ack["stale"])
        assertEquals(5, prefs.settings.lastAppliedBatch)
        assertEquals(0, prefs.settings.partialBatch)
    }

    @Test
    fun `discard after a restart waits for the batch and keeps the selected app's rows`() = runTest {
        val anki = FakeAnki().apply {
            source = "B"
            sourceLabels = mapOf("B" to "App B")
        }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val first = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        assertTrue(first.pushState())
        val own = sentCard(ciq)
        val mixed = WatchMessage.Answers(
            5,
            ans = listOf(listOf(CID_100, "100", 0, 3, 4000, 0), listOf(own[0], own[1], own[2], 4, 4000, 0)),
            act = emptyList(),
        )
        first.applyAnswers(mixed)
        assertTrue(anki.answered.isEmpty())

        val restarted = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        assertEquals(WaitingResult.DONE, restarted.discardWaiting(restarted.waiting()!!))
        assertTrue(ciq.sent.isEmpty())
        restarted.applyAnswers(mixed)

        assertEquals(listOf(Triple(100L, 0, 4)), anki.answered)
        assertEquals(1, ciq.sent.single()["applied"])
        assertEquals(1, ciq.sent.single()["stale"])
    }

    @Test
    fun `a discard does not carry over to the next batch`() = runTest {
        val anki = FakeAnki().apply { source = "B" }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        engine.applyAnswers(answers(5))
        assertNull(engine.waitingForSelected())
        assertEquals(WaitingResult.DONE, engine.discardWaiting(engine.waiting()!!))

        engine.applyAnswers(answers(6))

        assertEquals(SyncEngine.ReplayBlock.WaitingFor("App A"), engine.ui.value.replayBlock)
        assertEquals(1, ciq.sent.size)
        assertEquals(5, prefs.settings.lastAppliedBatch)
        assertTrue(anki.answered.isEmpty())
    }

    // CID_100 belongs to A. The other rows name no app, or belong to C.
    private fun mixed(vararg rest: List<Any?>) = WatchMessage.Answers(
        5, ans = listOf(listOf<Any?>(CID_100, "100", 0, 3, 4000, 0)) + rest, act = emptyList(),
    )

    @Test
    fun `a discard still applies legacy rows to the selected app`() = runTest {
        val anki = FakeAnki().apply { source = "B" }
        val ciq = FakeCiq()
        val engine = SyncEngine(anki, ciq, FakePrefs(), this, clock = { 1_000_000L })
        engine.applyAnswers(mixed(listOf("300:1", "300", 1, 2, 4000, 0)))
        assertTrue(anki.answered.isEmpty())

        assertEquals(WaitingResult.DONE, engine.discardWaiting(engine.waiting()!!))

        assertEquals(listOf(Triple(300L, 1, 2)), anki.answered)
        assertEquals(listOf("B"), anki.answerSources)
        assertEquals(1, ciq.sent.single()["applied"])
        assertEquals(1, ciq.sent.single()["stale"])
    }

    @Test
    fun `a discard covers only the app it named`() = runTest {
        val anki = FakeAnki().apply {
            source = "B"
            sourceLabels = mapOf("A" to "App A", "B" to "App B", "C" to "App C")
        }
        val ciq = FakeCiq()
        val engine = SyncEngine(anki, ciq, FakePrefs(), this, clock = { 1_000_000L })
        engine.applyAnswers(mixed(listOf(CID_300_C, "300", 0, 2, 4000, 0)))

        assertEquals(WaitingResult.DONE, engine.discardWaiting(engine.waiting()!!))

        assertTrue(ciq.sent.isEmpty())
        assertEquals(SyncEngine.ReplayBlock.WaitingFor("App C"), engine.ui.value.replayBlock)
        assertEquals("C", engine.waiting()!!.source)

        anki.source = "C"
        assertEquals(WaitingResult.DONE, engine.sendWaiting(engine.waiting()!!))
        assertEquals(listOf("C"), anki.answerSources)
        assertEquals(5, ciq.sent.single()["batch"])
    }

    @Test
    fun `a late confirmation does not discard the batch that replaced the one shown`() = runTest {
        val anki = FakeAnki().apply { source = "B" }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val first = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        first.applyAnswers(answers(5))
        val shown = first.waiting()!!

        // The next batch, then a reinstalled watch app that counts from the same id again.
        val reused = WatchMessage.Answers(
            5, ans = listOf(listOf(CID_200, "200", 0, 1, 4000, 0)), act = emptyList(),
        )
        for (replacement in listOf(answers(6), reused)) {
            first.applyAnswers(replacement)
            val restarted = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
            for (engine in listOf(first, restarted)) {
                assertEquals(WaitingResult.CHANGED, engine.discardWaiting(shown))
                assertNotNull(engine.waiting())
            }
        }
        assertTrue(ciq.sent.isEmpty())

        anki.source = "A"
        assertEquals(WaitingResult.DONE, first.sendWaiting(first.waiting()!!))
        assertEquals(listOf(Triple(200L, 0, 1)), anki.answered)
    }

    @Test
    fun `a confirmed discard does not cover a later batch with the same id`() = runTest {
        val anki = FakeAnki().apply { source = "B" }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val first = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        first.applyAnswers(answers(5))
        // The phone restarted, so the discard waits for the watch to resend the batch.
        val restarted = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        assertEquals(WaitingResult.DONE, restarted.discardWaiting(restarted.waiting()!!))

        restarted.applyAnswers(
            WatchMessage.Answers(5, ans = listOf(listOf(CID_200, "200", 0, 1, 4000, 0)), act = emptyList()),
        )

        assertTrue(ciq.sent.isEmpty())
        assertNotNull(restarted.waiting())
    }

    @Test
    fun `provider change while building state aborts the push`() = runTest {
        val anki = FakeAnki().apply { afterDeckRead = { source = "B" } }
        val ciq = FakeCiq()
        val engine = SyncEngine(anki, ciq, FakePrefs(), this, clock = { 1_000_000L })

        assertEquals(false, engine.pushState())
        assertTrue(ciq.pushes.isEmpty())
    }

    @Test
    fun `provider change during soft delete cannot tag the other provider`() = runTest {
        val anki = FakeAnki()
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        assertTrue(engine.pushState())
        val card = sentCard(ciq)
        val pending = WatchMessage.Answers(5, emptyList(), listOf(listOf(card[0], card[1], card[2], "del")))
        anki.afterSuspend = { anki.source = "B" }

        engine.applyAnswers(pending)

        assertEquals(listOf(100L to 0), anki.suspended)
        assertTrue(anki.tags.isEmpty())
        assertTrue(ciq.sent.isEmpty())
        assertEquals(0, prefs.settings.lastAppliedBatch)

        anki.source = "A"
        anki.afterSuspend = null
        engine.applyAnswers(pending)
        assertEquals(listOf("A"), anki.tagSources)
        assertEquals(5, prefs.settings.lastAppliedBatch)
    }

    @Test
    fun `applies a batch, acks, records replays, pushes fresh state`() = runTest {
        val anki = FakeAnki()
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })

        engine.applyAnswers(answers(batch = 5))

        assertEquals(listOf(Triple(100L, 0, 3)), anki.answered)
        assertEquals(listOf(100L to FLAG_TAG), anki.tags)
        assertEquals(5, prefs.settings.lastAppliedBatch)
        assertEquals(listOf(1 to 0L), prefs.replays.map { it.first to it.second / 100_000 })
        val ack = ciq.sent.single()
        assertEquals(5, ack["batch"])
        assertEquals(true, ack["ok"])
        assertEquals(2, ack["applied"])
        assertEquals(0, ack["stale"])
        assertEquals(1, ciq.pushes.size) // fresh state after replay
        assertEquals(1, anki.syncRequests)
    }

    @Test
    fun `duplicate batch is re-acked but never re-applied`() = runTest {
        val anki = FakeAnki()
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })

        engine.applyAnswers(answers(batch = 5))
        val answeredAfterFirst = anki.answered.size
        engine.applyAnswers(answers(batch = 5))

        assertEquals(answeredAfterFirst, anki.answered.size)
        assertEquals(2, ciq.sent.size)
        val reAck = ciq.sent.last()
        assertEquals(5, reAck["batch"])
        assertEquals(0, reAck["applied"])
        assertEquals(1, ciq.pushes.size) // no second push either
    }

    @Test
    fun `failed rows count as stale`() = runTest {
        val anki = FakeAnki().apply { failAnswers = true }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })

        engine.applyAnswers(
            WatchMessage.Answers(3, ans = listOf(listOf(CID_100, "100", 0, 3, 100, 0)), act = emptyList())
        )

        val ack = ciq.sent.single()
        assertEquals(0, ack["applied"])
        assertEquals(1, ack["stale"])
        assertTrue(prefs.replays.isEmpty())
    }

    @Test
    fun `answers the flashcard app can't save stay on the watch until it can`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })

        engine.applyAnswers(answers(batch = 5))

        assertTrue(ciq.sent.isEmpty()) // an ack would make the watch drop them
        assertTrue(ciq.pushes.isEmpty())
        assertEquals(0, prefs.settings.lastAppliedBatch)
        assertTrue(prefs.replays.isEmpty())

        anki.answersUntilGone = Int.MAX_VALUE
        engine.applyAnswers(answers(batch = 5))

        assertEquals(listOf(Triple(100L, 0, 3)), anki.answered)
        assertEquals(5, ciq.sent.single()["batch"])
        assertEquals(5, prefs.settings.lastAppliedBatch)
    }

    @Test
    fun `a batch cut short continues where it stopped`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 1 }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this, clock = { 1_000_000L })
        val batch = WatchMessage.Answers(
            batch = 5,
            ans = listOf(
                listOf(CID_100, "100", 0, 3, 4000, 0),
                listOf(CID_200, "200", 0, 1, 4000, 0),
            ),
            act = listOf(listOf(CID_200, "200", 0, "flag")),
        )

        engine.applyAnswers(batch)
        assertTrue(ciq.sent.isEmpty())

        anki.answersUntilGone = Int.MAX_VALUE
        engine.applyAnswers(batch)

        assertEquals(listOf(Triple(100L, 0, 3), Triple(200L, 0, 1)), anki.answered)
        assertEquals(listOf(200L to FLAG_TAG), anki.tags)
        assertEquals(listOf(1, 1), prefs.replays.map { it.first })
        assertEquals(5, ciq.sent.single()["batch"])
        assertEquals(0, prefs.settings.partialBatch) // a later batch 5 is applied in full
    }

    @Test
    fun `del action suspends and tags`() = runTest {
        val anki = FakeAnki()
        val ciq = FakeCiq()
        val engine = SyncEngine(anki, ciq, FakePrefs(), this, clock = { 1_000_000L })

        engine.applyAnswers(
            WatchMessage.Answers(2, ans = emptyList(), act = listOf(listOf(CID_100, "100", 0, "del")))
        )

        assertEquals(listOf(100L to 0), anki.suspended)
        assertEquals(listOf(100L to DELETE_TAG), anki.tags)
    }

    @Test
    fun `pushState builds increasing rev and persists on ack`() = runTest {
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(FakeAnki(), ciq, prefs, this, clock = { 1_000_000L })

        assertTrue(engine.pushState())
        assertEquals(1, prefs.settings.lastRev)
        assertTrue(engine.pushState())
        assertEquals(2, prefs.settings.lastRev)
        assertEquals(listOf(1, 2), ciq.pushes.map { it.second })
        // front got HTML-cleaned
        val firstChunk = ciq.pushes[0].first[0]
        val row = (firstChunk["cards"] as List<*>)[0] as List<*>
        assertEquals("front", row[4])
    }

    @Test
    fun `cfg carries the tick mode, default interval, and follows the setting`() = runTest {
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(FakeAnki(), ciq, prefs, this, clock = { 1_000_000L })

        assertTrue(engine.pushState())
        val first = ciq.pushes[0].first[0]["cfg"] as Map<*, *>
        assertEquals(SettingsStore.TICK_INTERVAL, first["tm"])

        prefs.settings = prefs.settings.copy(tickMode = SettingsStore.TICK_WORD)
        assertTrue(engine.pushState())
        val second = ciq.pushes[1].first[0]["cfg"] as Map<*, *>
        assertEquals(SettingsStore.TICK_WORD, second["tm"])
    }
    @Test
    fun `a stale send confirmation must not retry a replacement batch`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this)
        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!

        engine.applyAnswers(answers(6))
        anki.answersUntilGone = Int.MAX_VALUE
        assertEquals(WaitingResult.CHANGED, engine.sendWaiting(shown))
        assertTrue(anki.answered.isEmpty())
        assertEquals(6, engine.waiting()!!.batch)
    }

    @Test
    fun `a stale send confirmation must not authorize a switch away from a newer wait`() = runTest {
        val anki = FakeAnki().apply {
            answersUntilGone = 0
            sourceLabels = mapOf("A" to "App A", "B" to "App B", "C" to "App C")
        }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this)
        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!
        engine.applyAnswers(WatchMessage.Answers(6, listOf(listOf(CID_300_C, "300", 0, 3, 4000, 0)), emptyList()))
        assertEquals("C", engine.waiting()!!.source)
        assertEquals(WaitingResult.CHANGED, engine.sendWaiting(shown))
        assertTrue(ciq.sent.isEmpty())
    }

    @Test
    fun `a stale send must not retry changed rows with the same batch number`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val ciq = FakeCiq()
        val engine = SyncEngine(anki, ciq, FakePrefs(), this)
        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!
        engine.applyAnswers(WatchMessage.Answers(5, listOf(listOf(CID_200, "200", 0, 1, 4000, 0)), emptyList()))
        anki.answersUntilGone = Int.MAX_VALUE

        assertEquals(WaitingResult.CHANGED, engine.sendWaiting(shown))
        assertTrue(anki.answered.isEmpty())
        assertEquals(5, engine.waiting()!!.batch)
    }

    @Test
    fun `a repeated discard after restart is no longer a valid confirmation`() = runTest {
        val anki = FakeAnki().apply { source = "B" }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        SyncEngine(anki, ciq, prefs, this).applyAnswers(answers(5))
        val engine = SyncEngine(anki, ciq, prefs, this)
        val shown = engine.waiting()!!
        assertEquals(WaitingResult.DONE, engine.discardWaiting(shown))

        assertEquals(WaitingResult.CHANGED, engine.discardWaiting(shown))
        assertTrue(ciq.sent.isEmpty())
    }


    @Test
    fun `stale confirmations cannot invoke the provider switch callback`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val engine = SyncEngine(anki, FakeCiq(), FakePrefs(), this)
        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!
        engine.applyAnswers(answers(6))
        var choices = 0
        assertEquals(WaitingResult.CHANGED, engine.sendWaiting(shown) { choices++; true })
        assertEquals(WaitingResult.CHANGED, engine.discardWaiting(shown) { choices++; true })
        assertEquals(0, choices)
        assertEquals(6, engine.waiting()!!.batch)
    }

    /** Closes the screen that runs [action] while the replay is being saved. */
    private suspend fun TestScope.closeScreenWhileSaving(prefs: FakePrefs, action: suspend () -> Unit) {
        val saving = CompletableDeferred<Unit>()
        val saved = CompletableDeferred<Unit>()
        prefs.whileSaving = {
            saving.complete(Unit)
            saved.await()
        }
        val screen = launch { action() }
        saving.await()
        screen.cancel()
        saved.complete(Unit)
        screen.join()
        prefs.whileSaving = {}
    }

    @Test
    fun `closing the screen during a send neither repeats answers nor switches`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, FakeCiq(), prefs, this)
        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!
        anki.answersUntilGone = Int.MAX_VALUE
        var choices = 0
        closeScreenWhileSaving(prefs) { engine.sendWaiting(shown) { choices++; true } }

        engine.applyAnswers(answers(5))

        assertEquals(1, anki.answered.size)
        assertEquals(0, choices)
    }

    @Test
    fun `closing the screen during a discard does not repeat answers`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, FakeCiq(), prefs, this)
        val batch = WatchMessage.Answers(
            5, listOf(listOf(CID_100, "100", 0, 3, 4000, 0), listOf("200:0", "200", 0, 3, 4000, 0)), emptyList(),
        )
        engine.applyAnswers(batch)
        val shown = engine.waitingForSelected()!!
        anki.answersUntilGone = Int.MAX_VALUE
        closeScreenWhileSaving(prefs) { engine.discardWaiting(shown) { anki.source = "B"; true } }

        engine.applyAnswers(batch)

        assertEquals(listOf(Triple(200L, 0, 3)), anki.answered)
    }

    @Test
    fun `failed discard switch leaves the exact pending batch intact`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val ciq = FakeCiq()
        val prefs = FakePrefs()
        val engine = SyncEngine(anki, ciq, prefs, this)
        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!
        assertEquals(WaitingResult.NOT_SWITCHED, engine.discardWaiting(shown) { false })
        assertEquals(shown, engine.waiting())
        assertEquals(false, prefs.settings.partialDiscarded)
        assertTrue(ciq.sent.isEmpty())
    }

    @Test
    fun `valid send confirms the old app before invoking the switch callback`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val engine = SyncEngine(anki, FakeCiq(), FakePrefs(), this)
        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!
        var choices = 0
        assertEquals(WaitingResult.NOT_SENT, engine.sendWaiting(shown) { choices++; true })
        assertEquals(0, choices)
        anki.answersUntilGone = Int.MAX_VALUE
        assertEquals(WaitingResult.DONE, engine.sendWaiting(shown) {
            assertEquals(listOf("A"), anki.answerSources)
            choices++
            anki.source = "B"
            true
        })
        assertEquals(1, choices)
        assertEquals("B", anki.source)
    }

    @Test
    fun `after a restart a send says the app has not taken the reviews`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val prefs = FakePrefs()
        SyncEngine(anki, FakeCiq(), prefs, this).applyAnswers(answers(5))
        val restarted = SyncEngine(anki, FakeCiq(), prefs, this)
        val shown = restarted.waitingForSelected()!!
        var choices = 0

        assertEquals(WaitingResult.NOT_SENT, restarted.sendWaiting(shown) { choices++; true })
        assertEquals(0, choices)
        assertEquals(shown, restarted.waiting())
    }

    @Test
    fun `reviews are sent even if the switch then fails`() = runTest {
        val anki = FakeAnki().apply { answersUntilGone = 0 }
        val engine = SyncEngine(anki, FakeCiq(), FakePrefs(), this)
        engine.applyAnswers(answers(5))
        val shown = engine.waitingForSelected()!!
        anki.answersUntilGone = Int.MAX_VALUE

        assertEquals(WaitingResult.NOT_SWITCHED, engine.sendWaiting(shown) { false })
        assertEquals(1, anki.answered.size)
        assertNull(engine.waiting())
    }

    @Test
    fun `each refusal has its own message`() {
        assertNull(waitingRefusal(WaitingResult.DONE))
        assertEquals(R.string.waiting_not_sent, waitingRefusal(WaitingResult.NOT_SENT))
        assertEquals(R.string.waiting_changed, waitingRefusal(WaitingResult.CHANGED))
        assertEquals(R.string.waiting_not_switched, waitingRefusal(WaitingResult.NOT_SWITCHED))
    }
}
