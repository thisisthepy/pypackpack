package org.thisisthepy.python.multiplatform.packpack.utils

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MiniJsonTest {
    @Test
    fun parse_readsObjectsArraysStringsNumbersAndLiteralsInAnyKeyOrder() {
        val value = parseJson(" { \"b\" : [1, -2.5e1, true, false, null], \"a\": \"x\\\"\\u00e9\\n\" } ")

        assertEquals(mapOf("b" to listOf(1L, -25.0, true, false, null), "a" to "x\"é\n"), value)
    }

    @Test
    fun parse_refusesTrailingTextAndBrokenInput() {
        listOf("{\"a\": 1} x", "{\"a\" 1}", "[1,", "\"open").forEach { text ->
            assertFailsWith<IllegalArgumentException>(text) { parseJson(text) }
        }
    }
}
