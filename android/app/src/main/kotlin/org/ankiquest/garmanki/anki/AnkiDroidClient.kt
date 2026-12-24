package org.ankiquest.garmanki.anki

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.net.Uri
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

data class AnkiDeck(
    val id: Long,
    val name: String,
    val learn: Int,
    val review: Int,
    val new: Int,
    val dynamic: Boolean,
)

data class DueCard(
    val noteId: Long,
    val ord: Int,
    val buttonCount: Int,
    val nextTimes: List<String>,
)

data class CardQA(val questionHtml: String, val answerHtml: String)

class ProviderChanged : IllegalStateException("Flashcard app changed")

/** Seam for SyncEngine tests — AnkiDroidClient is the real implementation. */
interface AnkiBridge {
    fun sourceId(): String?
    fun sourceLabels(): Map<String, String>
    fun available(): Boolean
    fun hasPermission(): Boolean

    /** Whether the flashcard app can be asked for its decks right now. */
    fun reachable(source: String): Boolean
    fun listDecks(source: String): List<AnkiDeck>
    fun dueCards(source: String, deckId: Long, limit: Int): List<DueCard>
    fun cardQA(source: String, noteId: Long, ord: Int): CardQA?
    fun answerCard(source: String, noteId: Long, ord: Int, ease: Int, timeTakenMs: Long): Boolean
    fun suspendCard(source: String, noteId: Long, ord: Int): Boolean
    fun buryCard(source: String, noteId: Long, ord: Int): Boolean
    fun addTag(source: String, noteId: Long, tag: String): Boolean
    fun requestSync(source: String)
}

/**
 * All access to AnkiDroid (or AnkiQuest, when the user picks it) goes
 * through its ContentProvider (SCHEMA.md §7).
 */
class AnkiDroidClient(private val context: Context) : AnkiBridge {

    private val resolver get() = context.contentResolver
    private val json = Json { ignoreUnknownKeys = true }
    private val installed = AndroidInstalledApps(context)
    private val apps = FlashcardAppResolver(installed, PrefsPinStore(context), companionBuild(context))

    /** Which flashcard app is in use, or why none is. */
    fun appState(): FlashcardAppState = apps.resolve()

    /** User picked [app]; the caller then requests [FlashcardApp.permission]. */
    fun choose(app: FlashcardApp): Boolean = apps.choose(app)

    fun label(app: FlashcardApp): String = installed.label(app)

    fun icon(app: FlashcardApp): Drawable? = installed.icon(app)

    /** Chosen app, re-checked (package, certificate, authority) before every use. */
    private fun current(): FlashcardApp? = (apps.resolve() as? FlashcardAppState.Ready)?.app

    /** The verified app and its signing lineage, not merely the selected authority. */
    private fun identity(app: FlashcardApp): String? {
        val signers = installed.signerDigests(app.packageName)
        if (signers.isEmpty()) {
            return null
        }
        return app.packageName + "/" + signers.sorted().joinToString("+")
    }

    override fun sourceId(): String? = current()?.let(::identity)

    /** Local package metadata for the phone UI only; not permission to read or write. */
    override fun sourceLabels(): Map<String, String> = FlashcardApp.entries.mapNotNull { app ->
        identity(app)?.let { it to installed.label(app) }
    }.toMap()

    /** Resolve once per call, then use only that app's URI. Never fall back for bound work. */
    private fun bound(source: String): FlashcardApp {
        val app = current() ?: throw ProviderChanged()
        if (identity(app) != source) {
            throw ProviderChanged()
        }
        return app
    }

    override fun available(): Boolean = current() != null

    override fun hasPermission(): Boolean {
        val app = current() ?: return false
        return context.checkSelfPermission(app.permission) == PackageManager.PERMISSION_GRANTED
    }

    override fun reachable(source: String): Boolean {
        return runCatching {
            val app = bound(source)
            resolver.query(FlashCards.decksUri(app), null, null, null, null)?.use { true } ?: false
        }.getOrDefault(false)
    }

    /** Unbound UI deck picker reads the currently selected app only. */
    fun listDecks(): List<AnkiDeck> {
        val source = sourceId() ?: return emptyList()
        return listDecks(source)
    }

    override fun listDecks(source: String): List<AnkiDeck> {
        val app = bound(source)
        val out = mutableListOf<AnkiDeck>()
        resolver.query(FlashCards.decksUri(app), null, null, null, null)?.use { c ->
            val iId = c.getColumnIndex(FlashCards.Deck.DECK_ID)
            val iName = c.getColumnIndex(FlashCards.Deck.DECK_NAME)
            val iCounts = c.getColumnIndex(FlashCards.Deck.DECK_COUNTS)
            val iDyn = c.getColumnIndex(FlashCards.Deck.DECK_DYN)
            while (c.moveToNext()) {
                val counts = parseIntArray(if (iCounts >= 0) c.getString(iCounts) else null)
                out.add(
                    AnkiDeck(
                        id = c.getLong(iId),
                        name = c.getString(iName) ?: continue,
                        // DECK_COUNTS documented order: [learn, review, new]
                        learn = counts.getOrElse(0) { 0 },
                        review = counts.getOrElse(1) { 0 },
                        new = counts.getOrElse(2) { 0 },
                        dynamic = iDyn >= 0 && c.getInt(iDyn) == 1,
                    )
                )
            }
        }
        return out
    }

    override fun dueCards(source: String, deckId: Long, limit: Int): List<DueCard> {
        val app = bound(source)
        val out = mutableListOf<DueCard>()
        // Selection string format is parsed by AnkiDroid itself — documented
        // example: selector "limit=?, deckID=?", args ["5", "123456789"].
        resolver.query(
            FlashCards.scheduleUri(app),
            null,
            "limit=?, deckID=?",
            arrayOf(limit.toString(), deckId.toString()),
            null,
        )?.use { c ->
            val iNote = c.getColumnIndex(FlashCards.ReviewInfo.NOTE_ID)
            val iOrd = c.getColumnIndex(FlashCards.ReviewInfo.CARD_ORD)
            val iBtn = c.getColumnIndex(FlashCards.ReviewInfo.BUTTON_COUNT)
            val iNext = c.getColumnIndex(FlashCards.ReviewInfo.NEXT_REVIEW_TIMES)
            while (c.moveToNext()) {
                out.add(
                    DueCard(
                        noteId = c.getLong(iNote),
                        ord = c.getInt(iOrd),
                        buttonCount = if (iBtn >= 0) c.getInt(iBtn) else 4,
                        nextTimes = parseStringArray(if (iNext >= 0) c.getString(iNext) else null),
                    )
                )
            }
        }
        return out
    }

    override fun cardQA(source: String, noteId: Long, ord: Int): CardQA? {
        val app = bound(source)
        val uri = FlashCards.notesUri(app).buildUpon()
            .appendPath(noteId.toString())
            .appendPath("cards")
            .appendPath(ord.toString())
            .build()
        resolver.query(
            uri,
            arrayOf(FlashCards.Card.QUESTION_SIMPLE, FlashCards.Card.ANSWER_PURE),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) {
                return CardQA(
                    questionHtml = c.getString(0) ?: "",
                    answerHtml = c.getString(1) ?: "",
                )
            }
        }
        return null
    }

    override fun answerCard(source: String, noteId: Long, ord: Int, ease: Int, timeTakenMs: Long): Boolean {
        val app = bound(source)
        val values = ContentValues().apply {
            put(FlashCards.ReviewInfo.NOTE_ID, noteId)
            put(FlashCards.ReviewInfo.CARD_ORD, ord)
            put(FlashCards.ReviewInfo.EASE, ease)
            put(FlashCards.ReviewInfo.TIME_TAKEN, timeTakenMs)
        }
        return resolver.update(FlashCards.scheduleUri(app), values, null, null) > 0
    }

    override fun suspendCard(source: String, noteId: Long, ord: Int): Boolean =
        setScheduleFlag(source, noteId, ord, FlashCards.ReviewInfo.SUSPEND)

    override fun buryCard(source: String, noteId: Long, ord: Int): Boolean =
        setScheduleFlag(source, noteId, ord, FlashCards.ReviewInfo.BURY)

    private fun setScheduleFlag(source: String, noteId: Long, ord: Int, column: String): Boolean {
        val app = bound(source)
        val values = ContentValues().apply {
            put(FlashCards.ReviewInfo.NOTE_ID, noteId)
            put(FlashCards.ReviewInfo.CARD_ORD, ord)
            put(column, 1)
        }
        return resolver.update(FlashCards.scheduleUri(app), values, null, null) > 0
    }

    override fun addTag(source: String, noteId: Long, tag: String): Boolean {
        val app = bound(source)
        val noteUri = Uri.withAppendedPath(FlashCards.notesUri(app), noteId.toString())
        var tags = ""
        resolver.query(noteUri, arrayOf(FlashCards.Note.TAGS), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                tags = c.getString(0) ?: ""
            } else {
                return false
            }
        } ?: return false
        val list = tags.split(" ").filter { it.isNotBlank() }
        if (list.contains(tag)) {
            return true // already tagged — idempotent
        }
        val values = ContentValues().apply {
            put(FlashCards.Note.TAGS, (list + tag).joinToString(" "))
        }
        bound(source)
        return resolver.update(noteUri, values, null, null) > 0
    }

    override fun requestSync(source: String) {
        val app = bound(source)
        // AnkiDroid rate-limits this to once per 5 minutes on its side too.
        context.sendBroadcast(Intent(FlashCards.SYNC_ACTION).setPackage(app.packageName))
    }

    private fun parseIntArray(raw: String?): List<Int> = try {
        if (raw == null) emptyList()
        else json.parseToJsonElement(raw).jsonArray.mapNotNull { it.jsonPrimitive.intOrNull }
    } catch (t: Throwable) {
        emptyList()
    }

    private fun parseStringArray(raw: String?): List<String> = try {
        if (raw == null) emptyList()
        else json.parseToJsonElement(raw).jsonArray.map { it.jsonPrimitive.content }
    } catch (t: Throwable) {
        emptyList()
    }
}
