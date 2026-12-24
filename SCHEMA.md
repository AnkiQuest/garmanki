# SCHEMA.md — garmanki data contract (v1)

Single source of truth for the watch ↔ companion protocol. Change this
file first, then both clients. Decisions behind it: `DECYZJE.md`.

Watch app UUID: `b1b0cef8a5b246af9c8ea2951c2d6bba`.

## §1 Principles

- Protocol marker `p:1` on every message. Consumers MUST ignore messages
  with an unknown `p`.
- Handshake carries `pv` — the **protocol/contract version** of this
  document (currently `1`). The watch sends it in `hello` (§3); the
  companion echoes its own in state-push `seq:1` (§4). `pv` is distinct
  from `p`: `p` is a per-message envelope gate, `pv` lets each side detect
  that the peer implements a different contract revision and warn the user.
  A mismatch is a *soft* signal — both sides SHOULD still attempt to
  interoperate (forward-compat rides on short keys + ignore-unknown).
  Bump `pv` only on a **non-backward-compatible** change to this contract;
  purely additive-optional fields (e.g. new `cfg` keys, §8) keep the same
  `pv`. A peer that omits `pv` (a build predating this field) is treated as
  compatible.
- Transport v1 is Connect IQ phone-app messaging (BLE). Message shapes are
  transport-agnostic so an HTTP path can be added later (D2).
- The scheduler lives in AnkiDroid. The watch never computes intervals —
  it shows the labels it was given and reports (ease, timeTaken).
- Anki note ids are 64-bit epoch-ms values → always sent as
  **decimal strings** (`nid`). Monkey C Number is 32-bit. Card identity
  (`cid`) is an opaque String, never parsed by the watch.
- Short keys everywhere: BLE payload budget is ~16 KB per message.

## §2 Card record

`[cid, nid, ord, deckIdx, front, back, [nt1, nt2, nt3, nt4]]`

- `cid`, `nid` — String (see §1); `ord` — Int (card template ordinal).
  The companion derives `cid` from the verified app's package and
  signing lineage, note id and ordinal (first 128 bits of SHA-256,
  Base64URL without padding). The watch echoes it unchanged in every
  queued answer and action. The row format and protocol version stay
  the same.
- `deckIdx` — Int index into the `decks` array of the same state rev.
- `front`, `back` — plain text, companion-rendered from card HTML
  (see §6), each ≤ 300 chars **and** ≤ 600 bytes UTF-8 (companion
  truncates with `…`). The byte cap matters because Arabic Presentation
  Forms (§6) cost 3 B per letter; the watch never parses or re-measures
  the text, so its worst-case RAM per field stays at 600 B.
- `nt1..nt4` — next-interval labels for Again/Hard/Good/Easy
  (AnkiDroid `NEXT_REVIEW_TIMES`), e.g. `"<1 min"`, `"3 d"`. Always 4
  entries; empty string when unknown.

## §3 Messages, watch → phone

| msg | shape |
|---|---|
| hello | `{p:1, t:"h", pv:<Int>, rev:<Int or null>, pend:<Int>}` |
| answers | `{p:1, t:"a", batch:<Int>, ans:[…], act:[…]}` |
| state ack | `{p:1, ack:<rev>, ok:<Bool>, err?:<String>}` |

- `hello` — sent on app start and on manual sync. `pv` = watch's
  protocol/contract version (§1), `rev` = state revision currently held
  (null = none), `pend` = queued answer+action count.
- `answers.ans` — `[[cid, nid, ord, ease, timeMs, epochSec]…]`;
  `ease` 1–4 (Again/Hard/Good/Easy), `timeMs` capped at 60000,
  `epochSec` = watch Unix time at answer (informational only; AnkiDroid
  applies at replay time — see D3 in DECYZJE.md).
- `answers.act` — `[[cid, nid, ord, action]…]`,
  `action ∈ {"susp","bury","flag","del"}`.
- `batch` — watch-side monotonic Int. The companion MUST treat a batch id
  it has already applied as a duplicate: re-ack, do not re-apply. It MUST
  NOT ack a batch it could not finish because the flashcard app does not
  respond or the selected app does not match the row's `cid`: the watch
  keeps the rows and resends the same batch, and the companion continues
  after the rows it already handled. The phone shows the originating
  app if its installed package and signing lineage can be identified;
  otherwise it shows that the original app is unavailable. Neither case
  discards or acknowledges the pending answers by itself. Choosing another
  app while a batch waits for the selected one asks first: send it now, or
  discard it. The warning offers the same discard, also for an uninstalled
  app. A discard covers only what the question was about: the rows of that
  batch, identified by its id and content, that wait for the app it named.
  They count as `stale`. The selected app's rows are applied, and rows for
  a third app make the batch wait again. If another batch waits by the time
  the user confirms, nothing is discarded. Legacy `noteId:ord` CIDs
  retain their historical selected-app behavior, in a discarded batch too;
  the companion accepts the legacy form only when it exactly matches that
  row’s note and ordinal.

## §4 Messages, phone → watch

State push, chunked; every chunk:
`{p:1, t:"s", rev:<Int>, seq:<k 1..n>, of:<n>, cards:[<§2>…]}`

Chunk `seq:1` additionally carries:
- `pv: <Int>` — companion's protocol/contract version (§1).
- `decks: [[deckIdx, deckId, name, nNew, nLrn, nRev]…]` — `deckId` as
  String, counts are today's due counts; max 8 decks.
- `stats: [doneToday, streak]` — companion-computed (§7).
- `cfg: {…}` — optional watch-UI configuration (§8). Omitted `cfg`
  changes nothing on the watch (config is sticky).

Rules (mirrors notes_and_codes PhoneSync): a fresh `seq:1` discards any
partial set; incomplete sets expire after 60 s; watch acks the assembled
rev with `{p:1, ack:rev, ok:…}` and replaces its whole store
transactionally (no incremental merge in v1).

Answers ack: `{p:1, t:"aa", batch:<Int>, ok:<Bool>, applied:<Int>,
stale:<Int>, err?:<String>}`. On `ok:true` the watch drops queued rows
with id ≤ batch. After a successful replay the companion SHOULD push a
fresh state rev.

## §5 Watch storage (Application.Storage)

| key | value |
|---|---|
| `rev` | Int state revision |
| `decks` | decks array as received (§4) |
| `stats` | `[doneToday, streak]` |
| `cards_<i>` | Array of §2 records, re-chunked ≤ ~24 KB per key |
| `cards_n` | Int — number of `cards_<i>` keys |
| `q` | Array of queued rows: `["a",…ans row]` / `["x",…act row]` |
| `batch` | Int — last batch id assigned |
| `sent` | `[batch, count]` — the first `count` rows of `q` frozen into unacked `batch`; a resend (also after an app restart) carries exactly these rows, later rows wait for the next batch (TASK-43) |
| `actionMap` | Dictionary — event→ease overrides, §8 `am` stored verbatim |
| `cardActions` | Array — enabled card actions, §8 `ca` stored verbatim |
| `guideReset` | Int — last §8 `gr` value seen |
| `tickMode` | Int — §8 `tm` (0 color, 1 +interval, 2 +word), absent = 1 |
| `onboardingSeen` | Bool — first-run guide already shown (GAR-03) |
| `demoRemoved` | Bool — user removed the built-in sample deck (TASK-40) |
| `newsSeen` | String — `WhatsNew.NOTES_ID` of the last "What's new" screen shown or skipped by the guide (TASK-44) |

The built-in sample deck (20 Esperanto → English cards, `DemoDeck.mc`)
is not part of the pushed state: deck index `-1`, card ids `"demo<i>"`,
never stored under `cards_<i>`, and its answers / card actions are never
queued in `q` — the companion never sees it.

Caps: 8 decks × 100 cards default (companion setting), hard cap 400
cards total on watch; storage value limit is 32 KB/key.

## §6 Companion HTML → text

Applied to AnkiDroid's rendered question/answer HTML, in order:
strip `[sound:…]` and `[anki:tts]…[/anki:tts]`; drop `<img…>` and
`<style>`/`<script>` blocks with their content; `<br>` and `<div>`/`<p>`
(opening or closing) → `\n`; strip remaining tags; decode entities; collapse blank lines and
trim. Cloze prompts arrive already rendered as `[...]` — kept as-is.
Then, in order: normalize to **NFC** (the watch fonts draw precomposed
letters such as `ā ḥ š`, combining marks are unreliable); truncate to 300
chars; if the text contains **Arabic harakat** (U+064B–0652, U+0670)
replace every basic Arabic letter (U+0621–064A) with its contextual
Presentation Forms-B glyph, keeping harakat right after the base letter
(plain Arabic without harakat is sent unchanged — the watch joins it
itself); finally cap at 600 bytes UTF-8 at a code point boundary. Not
shaped: lam-alef ligatures and Persian/Urdu letters outside
U+0621–064A. Measured on a Forerunner 965 only (PC-003).
If `front` ends up empty → skip the card and count it as `skipped`
(surfaced in companion UI, never sent to the watch).

## §7 Companion behavior

- AnkiDroid via `FlashCardsContract` (permission
  `com.ichi2.anki.permission.READ_WRITE_DATABASE`): decks + due queue
  (`schedule` with `deckID`/`limit` selection) + per-card Q/A render.
- Flashcard app (PC-004): closed list in `anki/FlashcardApp.kt` —
  AnkiDroid (default, used without asking) and AnkiQuest
  (`org.ankiquest.ankidroid`, authority `org.ankiquest.ankidroid.flashcards`,
  permission `org.ankiquest.ankidroid.permission.READ_WRITE_DATABASE`,
  opt-in).
- Provider check (`anki/ProviderCheck.kt`), before every call: the
  authority must be held by the app's package, and one of its signing
  certificates (rotation history included) must match its key.
  AnkiDroid's key is built in: the release SHA-256 (Google Play,
  GitHub)
  `2071534F0F4B5E54AE952DD275D70DA6E3459EE69909D2AB1B4843C4C5B21A45`
  or F-Droid's
  `24A3D4756C62DD69C86DF69AA7FA327B2A6BF55F55C4A1749F99BD1DA75906BB`;
  otherwise AnkiDroid counts as not installed. A debuggable companion
  also accepts a self-built AnkiDroid. AnkiQuest's key is not known
  here: choosing AnkiQuest pins its package and SHA-256 signing
  certificate. A changed AnkiQuest certificate or squatted authority
  drops the choice and asks again; an uninstalled choice falls back to
  AnkiDroid.
- Replay: ease 1–4 → `EASE_1..EASE_4` with `TIME_TAKEN`; a card that
  fails to apply counts as `stale` only if its bound app is reachable.
  Check the same verified app before every query and mutation, including
  both steps of a soft delete. When the bound app does not respond
  (uninstalled, permission revoked, collection unavailable, selection
  changed), the batch stops there and is not acked (§3). A state push
  uses the same bound app for all its reads.
- Actions: `susp` → `SUSPEND=1`; `bury` → `BURY=1`;
  `flag` → append note tag `garmanki-flag`;
  `del` → `SUSPEND=1` + append tag `garmanki-delete` (soft delete —
  the user hard-deletes in Anki by tag filter; D4).
- After replay: broadcast `com.ichi2.anki.DO_SYNC` only to the last row's
  bound app if it is still selected (AnkiDroid rate-limits to 1/5 min).
- Stats: companion keeps a local log of applied answers; `doneToday` =
  answers applied today (watch-originated only), `streak` = consecutive
  days with ≥1 applied answer. AnkiDroid's revlog is not exposed via the
  API — these are companion-local numbers by design.
- Push triggers: manual button; auto-response to `hello` while the app
  process is alive. (BLE cannot reach a closed watch app; the watch
  cannot be reached push-style — v1 accepts this.)

## §8 Watch UI configuration (GAR-07)

Rides on chunk `seq:1` of a state push as `cfg`:

`cfg: {am: {<event>: <ease>…}, ca: [<action>…], gr: <Int>, tm: <Int>}`

- `am` — action map (GAR-04/05). Keys: `"up"`, `"down"`, `"start"`,
  `"tap"`, `"swipeR"`, `"swipeL"`, `"swipeU"`, `"swipeD"`. Values:
  ease 1–4 (Again/Hard/Good/Easy) or **0 = no grade on this event**.
  Omitted keys keep the watch defaults (DECYZJE.md D13–D16). Stored on
  the watch verbatim and overlaid onto the defaults, so a partial map
  from an older companion stays valid.
- `ca` — enabled card actions, subset of `["susp","bury","flag","del"]`;
  the review action menu lists only these. Omitted = all four.
- `gr` — guide-reset counter, companion-monotonic. The watch remembers
  the last value seen; a *different* value clears `onboardingSeen`
  (guide replays on next launch). The first value ever seen is stored
  without replaying the guide.

- `tm` — bezel marks on the watch answer screen: `0` color only, `1`
  color plus the card's next-interval label (`nt1..nt4`, §2) beside each
  grade tick, `2` color plus the grade word. Omitted = the watch keeps
  its stored value, initially `1`. Additive, so `pv` stays `1`. A watch
  that predates this key ignores it and keeps color-only ticks.

All of `am`/`ca`/`gr`/`tm` are individually optional. A watch build that
predates this section ignores `cfg` entirely; the companion always
sends the full current config (small, ~150 chars). The companion MUST
keep at least one event mapped to Again and one to Good (validated in
its settings UI).
