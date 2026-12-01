package com.bingemote

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyChangeGenerationTest {
    @After fun reset() = KeyChangeState.resetForTests()

    @Test fun clearsWhenNoMismatchSinceTheProbeStarted() {
        KeyChangeState.mark("pc")
        val g = KeyChangeState.generation("pc")
        assertTrue(KeyChangeState.clearIfUnchanged("pc", g))
        assertFalse(KeyChangeState.isChanged("pc"))
    }

    @Test fun aMismatchDuringTheProbeSurvivesIt() {
        KeyChangeState.mark("pc")
        val g = KeyChangeState.generation("pc")
        KeyChangeState.mark("pc")                      // a newer mismatch while the probe was in flight
        assertFalse(KeyChangeState.clearIfUnchanged("pc", g))
        assertTrue(KeyChangeState.isChanged("pc"))
    }

    @Test fun generationsArePerPc() {
        KeyChangeState.mark("a"); KeyChangeState.mark("b")
        val ga = KeyChangeState.generation("a")
        KeyChangeState.mark("b")
        assertTrue(KeyChangeState.clearIfUnchanged("a", ga))
        assertTrue(KeyChangeState.isChanged("b"))
        assertEquals(2L, KeyChangeState.generation("b"))
    }
}
