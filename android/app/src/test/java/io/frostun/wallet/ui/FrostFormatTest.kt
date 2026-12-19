package io.frostun.wallet.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class FrostFormatTest {

    @Test
    fun zecKeepsFourDecimalsByDefault() {
        assertEquals("1.2500", FrostFormat.zec(125_000_000))
        assertEquals("12.4800", FrostFormat.zec(1_248_000_000))
        assertEquals("0.0000", FrostFormat.zec(0))
    }

    @Test
    fun zecNeverRoundsAwayZatoshi() {
        assertEquals("0.00000001", FrostFormat.zec(1))
        assertEquals("4.22990001", FrostFormat.zec(422_990_001))
        assertEquals("0.0001", FrostFormat.zec(10_000))
    }

    @Test
    fun zecHandlesNegativeAndExtremes() {
        assertEquals("-0.4000", FrostFormat.zec(-40_000_000))
        assertEquals("92233720368.54775807", FrostFormat.zec(Long.MAX_VALUE))
        assertEquals("-92233720368.54775808", FrostFormat.zec(Long.MIN_VALUE))
    }

    @Test
    fun zecMinDecimals() {
        assertEquals("3", FrostFormat.zec(300_000_000, minDecimals = 0))
        assertEquals("3.5", FrostFormat.zec(350_000_000, minDecimals = 0))
        assertEquals("3.00000000", FrostFormat.zec(300_000_000, minDecimals = 8))
    }

    @Test
    fun signedZecUsesTypographicMinus() {
        assertEquals("+3.0000", FrostFormat.signedZec(300_000_000))
        assertEquals("\u22120.4000", FrostFormat.signedZec(-40_000_000))
        assertEquals("0.0000", FrostFormat.signedZec(0))
    }

    @Test
    fun groupHexForReadingAloud() {
        assertEquals("7F3A 19C2 88D0 4B1E", FrostFormat.groupHex("7f3a19c288d04b1e"))
        assertEquals("7F3A 19C2", FrostFormat.groupHex("7f3a:19c2:88d0", maxGroups = 2))
        assertEquals("A4", FrostFormat.groupHex("a4"))
    }

    @Test
    fun shortAddressKeepsBothEnds() {
        assertEquals("utest1\u2026r9k2f8", FrostFormat.shortAddress("utest1q8wz3k5f0m2xvlr9k2f8"))
        assertEquals("short", FrostFormat.shortAddress("short"))
    }

    @Test
    fun addressPartsCoverTheWholeAddress() {
        val a = "u1rk3v9mz2c0yq4wn7h8xg5q8e2rk"
        val (h, m, t) = FrostFormat.addressParts(a)
        assertEquals("u1rk3v", h)
        assertEquals("q8e2rk", t)
        assertEquals(a, h + m + t)
        assertEquals(Triple("abc", "", ""), FrostFormat.addressParts("abc"))
    }

    @Test
    fun breakableInsertsZeroWidthSpaces() {
        assertEquals("abcd\u200Befgh\u200Bij", FrostFormat.breakable("abcdefghij"))
        assertEquals("", FrostFormat.breakable(""))
        assertEquals("abcdefghij", FrostFormat.breakable("abcdefghij").replace("\u200B", ""))
    }
}
