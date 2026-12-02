package com.bingemote

import org.junit.Assert.assertEquals
import org.junit.Test

class PcCrumbTest {
    private val sep = " \u203A "
    @Test fun rootShowsItsOwnName() = assertEquals("Movies", pcCrumb("C:\\Users\\x\\Movies", "C:\\Users\\x\\Movies"))
    @Test fun blankPathUsesTheRoot() = assertEquals("Movies", pcCrumb("D:\\Movies", ""))
    @Test fun breadcrumbStartsAtTheFirstFolder() =
        assertEquals("Movies${sep}.Watched${sep}Cars", pcCrumb("C:\\Movies", "C:\\Movies\\.Watched\\Cars"))
    @Test fun caseAndSlashStyleDoNotMatter() =
        assertEquals("Movies${sep}Cars", pcCrumb("c:/movies/", "C:\\Movies\\Cars"))
    @Test fun nothingKnownFallsBackToMovies() = assertEquals("Movies", pcCrumb("", ""))
    @Test fun aPathOutsideTheRootKeepsTheOldTwoNameLine() =
        assertEquals("A${sep}B", pcCrumb("C:\\Movies", "C:\\X\\A\\B"))
}
