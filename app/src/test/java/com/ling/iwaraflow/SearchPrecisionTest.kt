package com.ling.iwaraflow

import org.junit.Assert.*
import org.junit.Test

class SearchPrecisionTest {
    @Test fun knownPhrasesAcrossScripts() {
        val q = SearchQuery.local("「Ｈａｔｓｕｎｅ　Ｍｉｋｕ」 钢琴")
        assertEquals(2, q.groups.size)
        listOf("初音ミク ピアノ", "하츠네 미쿠 piano", "HATSUNE–MIKU 鋼琴", "初音\u200b未来 piano").forEach {
            assertTrue(it, q.matchesTitle(it))
        }
        assertFalse(q.matchesTitle("Hatsune-Miku dance"))
        assertTrue(q.matchesTags(listOf("hatsune_miku", "피아노")))
        assertFalse(q.matchesTags(listOf("hatsune_miku_piano")))
        assertTrue(SearchQuery.local("Honkai: Star Rail").matchesTitle("崩壊：スターレイル"))
        assertEquals(2, SearchQuery.terms("Honkai: Star Rail robot").size)
        assertTrue(SearchQuery.local("『new year』").matchesTitle("새해"))
        assertTrue(SearchQuery.local("Valentine’s Day").matchesTitle("情人节"))
        assertTrue(SearchQuery.local("音乐视频").matchesTitle("Music-Video"))
    }

    @Test fun wordBoundariesRespectTheInputScript() {
        for ((term, longer) in listOf("café" to "caféteria", "мир" to "мирный", "cat" to "cat2", "α" to "αλφα")) {
            val q = SearchQuery.literal(term)
            assertFalse(term, q.matchesTitle(longer))
            assertTrue(term, q.matchesTitle("新作【$term】"))
        }
        assertFalse(SearchQuery.literal("my_studio").matchesAuthor(IwaraAuthor("1", "my-studio", "none")))
        assertFalse(SearchQuery.local("abc_def").matchesTags(listOf("abc-def")))
    }

    @Test fun twoTermsCannotBeSatisfiedByASharedGuess() {
        val q = SearchQuery.automatic(listOf(listOf("first", "SAME word"), listOf("second", "same_word")))
        assertFalse(q.matchesTitle("same word"))
        assertTrue(q.matchesTitle("first second"))
        val trusted = SearchQuery.knownAliases("舞蹈")!!
        val pair = SearchQuery.automatic(listOf(trusted, listOf("other", "dance")))
        assertEquals(trusted, pair.groups.first())
        assertFalse(pair.matchesTags(listOf("dance")))
        assertTrue(pair.matchesTitle("other ダンス"))
    }
}
