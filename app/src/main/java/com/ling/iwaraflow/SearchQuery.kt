package com.ling.iwaraflow

import java.text.Normalizer
import java.util.Locale

/** AND between input terms, OR only between spellings of the same term. */
data class SearchQuery(val groups: List<List<String>>) {
    // One complete term is enough for recall. Local validation checks every other term,
    // including mixed-language combinations, without a Cartesian product of API requests.
    val seeds: List<String> get() = groups.maxByOrNull { aliases ->
        aliases.maxOfOrNull { normalize(it).replace("_", "").length } ?: 0
    }.orEmpty()

    fun matchesTitle(title: String): Boolean {
        val text = normalize(title).replace('_', ' ')
        return matches { containsTerm(text, it) }
    }
    fun matchesAuthor(author: IwaraAuthor): Boolean {
        val name = normalize(author.name).replace('_', ' ')
        val handle = normalize(author.username).replace('_', ' ')
        return matches { containsTerm(name, it) || containsTerm(handle, it) }
    }
    fun matchesTags(tags: List<String>): Boolean {
        val keys = tags.map(::tagKey).toSet()
        return matches { tagKey(it) in keys }
    }

    private fun matches(predicate: (String) -> Boolean): Boolean =
        groups.isNotEmpty() && groups.all { aliases -> aliases.any(predicate) }

    companion object {
        private val invisible = Regex("[\u00ad\u200b\u200e\u200f\u2060\ufeff]")
        private val spaces = Regex("\\s+")
        private val separators = Regex("[\\s_:·・‐‑‒–—-]+")
        private fun clean(raw: String): String = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .replace(invisible, "").replace('’', '\'').trim()

        // ContentInterest also uses this text before filtering promotional lines. Keep line breaks.
        fun normalize(raw: String): String = clean(raw).lowercase(Locale.ROOT)

        fun tagKey(raw: String): String = normalize(raw).removePrefix("#")
            .replace(spaces, "_")

        private val tokens = Regex("\"([^\"]+)\"|“([^”]+)”|([^\\s,，、;；]+)")
        fun terms(raw: String): List<String> {
            val input = clean(raw).replace('「', '“').replace('」', '”').replace('『', '“').replace('』', '”')
            val matches = tokens.findAll(input).toList()
            val result = mutableListOf<String>()
            var index = 0
            while (index < matches.size) {
                val first = matches[index]
                var term = first.groupValues.drop(1).first { it.isNotEmpty() }.trim().removePrefix("#")
                var consumed = 1
                // Known multiword names are a single concept, not separately translated words.
                if (first.groupValues[3].isNotEmpty()) for (end in index + 1 until minOf(matches.size, index + 6)) {
                    val next = matches[end]
                    val gap = input.substring(matches[end - 1].range.last + 1, next.range.first)
                    if (next.groupValues[3].isEmpty() || gap.any { !it.isWhitespace() }) break
                    val phrase = input.substring(first.range.first, next.range.last + 1).removePrefix("#")
                    if (knownAliases(phrase) != null) { term = phrase; consumed = end - index + 1 }
                }
                if (term.isNotBlank()) result += term
                index += consumed
            }
            return result.distinctBy(::normalize)
        }

        fun literal(raw: String) = SearchQuery(terms(raw).map { listOf(it) })
        fun local(raw: String, aiPrecision: Boolean = false) = automatic(terms(raw).map { term ->
            knownAliases(term) ?: QueryTranslator.cached(term, aiPrecision, raw) ?: listOf(term)
        })

        /** One guessed alias cannot satisfy two distinct AND terms. User aliases are applied later. */
        internal fun automatic(groups: List<List<String>>): SearchQuery {
            if (groups.size < 2) return SearchQuery(groups)
            val owners = mutableMapOf<String, MutableSet<String>>()
            groups.forEach { group ->
                val owner = canonicalTag(group.first())
                group.forEach { owners.getOrPut(canonicalTag(it)) { mutableSetOf() }.add(owner) }
            }
            return SearchQuery(groups.map { group ->
                val owner = canonicalTag(group.first())
                group.filter { word ->
                    val key = canonicalTag(word)
                    key == owner || owners.getValue(key).size == 1
                }
            })
        }

        // Domain terms must never be sent to a general translator (e.g. 扶她 → Support Her).
        // First spelling is the canonical Iwara tag; all aliases are equivalent, not broader concepts.
        private val aliases: List<List<String>> = SearchQuery::class.java.getResourceAsStream("/search_aliases.tsv")
            ?.bufferedReader()?.useLines { lines -> lines.filter { it.isNotBlank() && !it.startsWith("#") }
                .map { it.split('\t').filter(String::isNotBlank) }.toList() }.orEmpty()
        private val aliasIndex = aliases.flatMap { group -> group.map { tagKey(it) to group } }.toMap()

        // Fold punctuation only for dictionary lookups. Unrelated whole tags stay distinct.
        private fun aliasGroup(term: String): List<String>? {
            val key = tagKey(term)
            return aliasIndex[key] ?: aliasIndex[key.replace(separators, "_")]
        }
        fun knownAliases(term: String): List<String>? = aliasGroup(term)
            ?.let { (listOf(term) + it).distinctBy(::normalize) }

        fun canonicalTag(raw: String): String = aliasGroup(raw)?.first() ?: tagKey(raw)
        private val patterns = object : LinkedHashMap<String, Regex>(128, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?) = size > 256
        }

        // Longest aliases win. Build once and scan each title/body once, using the
        // same script-aware word boundaries as literal search on Android's ICU.
        private val conceptPattern by lazy {
            val alternatives = aliasIndex.keys.map { it.replace('_', ' ') }.distinct()
                .sortedByDescending(String::length).map { termPattern(it).pattern }
            alternatives.takeIf { it.isNotEmpty() }?.joinToString("|")?.toRegex()
        }

        internal fun extractConcepts(text: String, concepts: MutableSet<String>): String {
            val normalized = text.replace('_', ' ')
            return conceptPattern?.replace(normalized) { match ->
                aliasGroup(match.value)?.firstOrNull()?.let(concepts::add)
                " "
            } ?: normalized
        }

        private fun containsTerm(text: String, term: String): Boolean {
            val needle = normalize(term).replace('_', ' ')
            if (needle.isBlank()) return false
            return termPattern(needle).containsMatchIn(text)
        }

        private fun termPattern(needle: String): Regex = synchronized(patterns) { patterns.getOrPut(needle) {
                val left = wordClass(needle.first())?.let { "(?<![$it])" }.orEmpty()
                val right = wordClass(needle.last())?.let { "(?![$it])" }.orEmpty()
                val phrase = if (' ' in needle && aliasGroup(needle) != null) {
                    needle.split(separators).joinToString(separators.pattern, transform = Regex::escape)
                } else needle.split(spaces).joinToString("\\s+", transform = Regex::escape)
                Regex(left + phrase + right)
            } }

        private val wordClasses = listOf("\\p{script=Latin}", "\\p{script=Cyrillic}", "\\p{script=Greek}")
            .map { Regex(it) to (it + "\\p{M}0-9") }
        private fun wordClass(char: Char): String? =
            if (char in '0'..'9') "\\p{script=Latin}0-9"
            else wordClasses.firstOrNull { it.first.matches(char.toString()) }?.second
    }
}
