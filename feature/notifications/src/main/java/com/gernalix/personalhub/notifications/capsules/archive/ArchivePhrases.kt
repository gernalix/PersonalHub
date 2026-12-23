package com.gernalix.personalhub.notifications.capsules.archive

import java.util.Locale
import org.json.JSONObject

/** Only the visible language is eligible. Keep the underlying payload and search index untouched. */
internal data class ArchivePhrase(val words: String, val range: IntRange) {
    override fun toString() = "ArchivePhrase"
}

// Start only at the beginning of a token. Do not retry every suffix of a long line without spaces.
private val nonWords = Regex("""(?<!\S)\S*(?:[@#_\p{N}]|://|\.[\p{L}]{2,}\b)\S*""")
private val word = Regex("""[\p{L}\p{M}]+""")
private val gaps = Regex("""[\s\p{Zs}]+""")
private val commonWords = """
    about after again also another available before been being below between both call calls called calling
    can click close come could contact contacts content conversation conversations copy day days dear did does
    doing done download each email enabled enter event events every file first follow following for from get
    gets getting going good group groups had has have hello help here hide home hour hours image images into
    just know last like liked link live location look mail make many media message messages messaging missed
    minute minutes more most much need needs new news next notification notifications notified now off one
    only open other our over people photo photos please post posted private read ready receive received recent
    reminder reply right running said saved seconds see send sent service settings share shared show sign some
    start started still take tap text than thank thanks that the their them then there these they thing this
    time today tomorrow two unread unknown until update updated updates video voice want was watch welcome
    well were what when where which who will with would yesterday you your anche ancora appena avere
    buongiorno buonasera ciao chiamata chiamate clicca codice con cosa dalla dalle del della delle dello dopo
    essere fatto foto gruppo hai inviato inviata inviati messaggio messaggi molto nella nelle non notifica
    notifiche nuovo nuova nuovi nuove oggi ora ore parla per puoi prima quando questa questo ricevuto ricevuta
    ricevuti rispondi sei senza sono sulla tempo tutti tutto una vedi visualizza vuoi grazie minuti domani
    ieri alle altro altra altri degli alla dal prossimo prossima promemoria disponibile disponibili stato
    stata sta adesso buona buono bene certo dentro dire ecco gli giorno informazione informazioni mentre miei
    nostro nostra persone sempre sarà stesso stessa tutte vostro vostra conferma numero anyone anything back
    bring check evening everyone finish friday great having leave looking meeting morning monday night
    saturday sunday sure tell thursday tuesday wednesday week weekend working world besked beskeder dag den
    der det dig din dine eller efter fra har hele her ikke kan klik lige mere minutter modtaget nye nyeste
    ogsaa også sendt skal som tak til tryk ved vil åbne læs android app apps chat online status system mobile
    device phone summary alert alerts google services giornata buone salve buon benvenuto abbiamo avete stanno
    tanti settimana ultime ultimi support visit meet trip note inbox security password access verifica
    troverai leggi scoprire apri consegnato invitato arrivato arrivata mattina sera
""".trim().split(Regex("""\s+""")).toSet()

/** Stops at punctuation and never turns a URL, a handle, an amount or a code into a keyword. */
internal fun phraseCandidates(text: String): List<ArchivePhrase> {
    if (text.isBlank()) return emptyList()
    val masked = nonWords.replace(text) { "·".repeat(it.value.length) }
    val words = word.findAll(masked).toList()
    fun useful(w: MatchResult) = w.value.length in 3..30 && w.value.lowercase(Locale.ROOT) !in commonWords
    val byLength = List(4) { mutableListOf<ArchivePhrase>() }
    val eligible = words.map(::useful)
    for ((i, first) in words.withIndex()) {
        if (!eligible[i]) continue
        for (j in i..minOf(i + 3, words.lastIndex)) {
            val range = first.range.first..words[j].range.last
            if (range.last - range.first >= 32 || !eligible[j]) break
            if (j > i && !gaps.matches(masked.substring(words[j - 1].range.last + 1, words[j].range.first))) break
            if (i == j && first.value.length < 4) continue
            byLength[j - i].add(ArchivePhrase(gaps.replace(text.substring(range), " "), range))
        }
    }
    return byLength.asReversed().flatten()
}

private fun ftsWords(words: String): String {
    // The existing FTS4 simple tokenizer folds ASCII only. Include common non-ASCII case variants.
    return words.split(' ').joinToString(" ") { term ->
        val variants = if (term.all { it.code < 128 }) listOf(term)
            else listOf(term, term.lowercase(Locale.ROOT), term.uppercase(Locale.ROOT),
                term.lowercase(Locale.ROOT).replaceFirstChar(Char::uppercase)).distinct()
        variants.joinToString(" OR ", if (variants.size > 1) "(" else "", if (variants.size > 1) ")" else "") { "\"$it\"" }
    }
}

private data class Publication(val key: String, val start: Long) {
    override fun toString() = "Publication"
}

/**
 * The archive contains callbacks, not one row per notification. A repost after removal counts again.
 * Use FTS to narrow the candidates and recheck whole words in title and body, never in sender JSON.
 * Keep the lock for one small batch so incoming notifications can continue to be recorded.
 */
internal fun ArchiveStore.phraseEvents(
    phrase: String, thresholdOnly: Boolean = false, checkActive: () -> Unit = {},
): List<Long> {
    if (phrase.length !in 4..32 || !phrase.split(' ').all { word.matches(it) }) return emptyList()
    val pattern = Regex("""(?<![\p{L}\p{M}\d_@#])""" +
        phrase.split(' ').joinToString("""[\s\p{Zs}]+""") { Regex.escape(it) } +
        """(?![\p{L}\p{M}\d_@])""", RegexOption.IGNORE_CASE)
    val found = linkedMapOf<Publication, Pair<Long, String>>()
    var cursor = Long.MAX_VALUE
    val terms = ftsWords(phrase)
    do {
        checkActive()
        val batch = read { db ->
            db.rawQuery("""
                SELECT e.id,e.nkey,e.captured,e.payload,
                    (SELECT max(p.id) FROM events p WHERE p.nkey=e.nkey AND p.id<=e.id AND p.kind IN ('POSTED','REMOVED'))
                FROM event_search JOIN events e ON e.id=event_search.docid
                WHERE event_search MATCH ? AND event_search.docid<? AND e.kind!='REMOVED'
                ORDER BY event_search.docid DESC LIMIT 32
            """.trimIndent(), arrayOf(terms, cursor.toString())).use { rows ->
                var count = 0
                while (rows.moveToNext()) {
                    count++
                    cursor = rows.getLong(0)
                    val key = Publication(rows.getString(1), rows.getLong(4))
                    if (key in found) continue
                    val snapshot = JSONObject(rows.getString(3))
                    if (snapshot.optBoolean("summary")) continue
                    if (listOf("title", "text", "bigText").any { field ->
                            val raw = snapshot.value(field)
                            pattern.containsMatchIn(raw) && pattern.containsMatchIn(nonWords.replace(raw, "·"))
                        }) {
                        found[key] = cursor to rows.getString(2)
                        if (thresholdOnly && found.size == 2) break
                    }
                }
                count
            }
        }
    } while (batch == 32 && (!thresholdOnly || found.size < 2))
    return found.values.sortedWith(compareByDescending<Pair<Long, String>> { it.second }.thenByDescending { it.first })
        .map { it.first }
}

/** One screen owns a small, short-lived cache. No excerpts or keywords are persisted. */
internal class ArchivePhraseLookup(private val store: ArchiveStore) {
    private val cache = android.util.LruCache<String, Boolean>(256)

    fun visible(text: String, checkActive: () -> Unit = {}): List<ArchivePhrase> {
        checkActive()
        val result = mutableListOf<ArchivePhrase>()
        val used = BooleanArray(text.length)
        for (candidate in phraseCandidates(text)) {
            checkActive()
            if (candidate.range.any { used[it] }) continue
            val key = candidate.words.lowercase(Locale.ROOT)
            val repeated = cache.get(key) ?: (store.phraseEvents(candidate.words, thresholdOnly = true, checkActive).size >= 2)
                .also { cache.put(key, it) }
            if (repeated) {
                result += candidate
                candidate.range.forEach { used[it] = true }
            }
        }
        return result.sortedBy { it.range.first }
    }
}
