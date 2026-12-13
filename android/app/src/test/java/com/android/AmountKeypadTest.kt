package com.android

import org.junit.Assert.assertEquals
import org.junit.Test

/** T024: on-screen keypad entry for the Receive amount (design: big amount, 3x4 keypad). */
class AmountKeypadTest {
    private fun type(vararg keys: String): String = keys.fold("") { acc, k -> AmountKeypad.press(acc, k) }

    @Test
    fun digitsAppendAndLeadingZeroIsReplaced() {
        assertEquals("12", type("1", "2"))
        assertEquals("5", type("0", "5"))
        assertEquals("0", type("0", "0"))
    }

    @Test
    fun dotStartsWithZeroAndOnlyOnce() {
        assertEquals("0.", type("."))
        assertEquals("1.5", type("1", ".", "5"))
        assertEquals("1.5", type("1", ".", "5", "."))
    }

    @Test
    fun atMostSixDecimalsAndSevenWholeDigits() {
        assertEquals("0.123456", type(".", "1", "2", "3", "4", "5", "6", "7"))
        assertEquals("1234567", type("1", "2", "3", "4", "5", "6", "7", "8"))
    }

    @Test
    fun backspaceRemovesLastCharacter() {
        assertEquals("1", AmountKeypad.press("12", AmountKeypad.BACKSPACE))
        assertEquals("", AmountKeypad.press("1", AmountKeypad.BACKSPACE))
        assertEquals("", AmountKeypad.press("", AmountKeypad.BACKSPACE))
    }

    @Test
    fun displayShowsZeroForEmptyAndKeepsTrailingDot() {
        assertEquals("0", AmountKeypad.display(""))
        assertEquals("12.", AmountKeypad.display("12."))
    }
}
