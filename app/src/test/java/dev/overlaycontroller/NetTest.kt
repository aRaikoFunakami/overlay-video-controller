package dev.overlaycontroller

import org.junit.Assert.assertEquals
import org.junit.Test

class NetTest {
    @Test fun displayNameDropsControlAndBidiCharacters() {
        assertEquals("Pixel Tablet", "Pixel\u202E Tablet\n".displayName().replace("  ", " "))
        assertEquals("abc", "\u2066a\u200Fb\u0007c\u2069".displayName())
        assertEquals(32, "x".repeat(100).displayName().length)
        assertEquals("Galaxy Tab S5e", "Galaxy Tab S5e".displayName())
    }
}
