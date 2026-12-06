package com.anycam.mobile.color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LookCatalogTest {
    @Test
    fun completeUpstreamCatalogIsExposed() {
        assertEquals(83, Looks.ALL.size)
        assertEquals(44, FilmLooks.ALL.size)
        assertEquals(6, Looks.ALL.count { it.x2dLook != null })
        assertEquals(20, Looks.ALL.count { it.category == "富士 X100VI" })
        assertEquals(Looks.ALL.size, Looks.ALL.map { it.id }.distinct().size)
        assertTrue(FilmLooks.ALL.all { it.filmId != null })
    }
}
