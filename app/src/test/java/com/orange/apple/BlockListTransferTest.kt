package com.orange.apple

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Schema v1 import/export (BlockListTransfer). The export vectors and
 * the README example document are Ring's own (spam-blocker/README.md),
 * carried over from Ring's test suite so a Ring export is verified to
 * land in Orange intact.
 */
class BlockListTransferTest {

    @Test fun `export carries version and prefixes`() {
        val json = BlockListTransfer.exportJson(
            listOf(
                PrefixRule("0800", PrefixRule.SCOPE_NATIONAL),
                PrefixRule("8190", PrefixRule.SCOPE_E164),
            )
        )
        val parsed = MiniJson.parse(json) as Map<*, *>
        assertEquals(1.0, parsed["version"])
        @Suppress("UNCHECKED_CAST")
        val prefixes = parsed["prefixes"] as List<Map<String, Any?>>
        assertEquals(2, prefixes.size)
        assertEquals("0800", prefixes[0]["prefix"])
        assertEquals("national", prefixes[0]["scope"])
        assertEquals("8190", prefixes[1]["prefix"])
        assertEquals("e164", prefixes[1]["scope"])
        // Export never carries numbers Orange cannot read back (hashed
        // cache / masked history): the arrays are present but empty.
        assertEquals(emptyList<Any?>(), parsed["allow"])
        assertEquals(emptyList<Any?>(), parsed["blockExact"])
        assertEquals(emptyList<Any?>(), parsed["reports"])
    }

    @Test fun `export then import round-trips the rules`() {
        val rules = listOf(
            PrefixRule("0800", PrefixRule.SCOPE_NATIONAL),
            PrefixRule("0501234", PrefixRule.SCOPE_NATIONAL),
            PrefixRule("8190", PrefixRule.SCOPE_E164),
        )
        val imported = BlockListTransfer.importJson(BlockListTransfer.exportJson(rules))
        assertEquals(rules, imported.prefixRules)
        assertEquals(emptyList<String>(), imported.blockExact)
        assertEquals(0, imported.skippedAllow)
        assertEquals(0, imported.skippedReports)
    }

    @Test fun `ring README example imports`() {
        // The schema v1 example from Ring's spam-blocker/README.md, verbatim.
        val readmeExample = """
            {
              "version": 1,
              "allow": ["+81312345678"],
              "blockExact": ["+819012345678"],
              "prefixes": [{ "prefix": "0800", "scope": "national" }, { "prefix": "8190", "scope": "e164" }],
              "reports": [{ "number": "+815012345678", "category": "fraud", "note": "", "ts": 1762000000000 }]
            }
        """.trimIndent()
        val imported = BlockListTransfer.importJson(readmeExample)
        assertEquals(
            listOf(
                PrefixRule("0800", PrefixRule.SCOPE_NATIONAL),
                PrefixRule("8190", PrefixRule.SCOPE_E164),
            ),
            imported.prefixRules,
        )
        assertEquals(listOf("+819012345678"), imported.blockExact)
        // allow / reports have no faithful home in Orange: counted, not imported.
        assertEquals(1, imported.skippedAllow)
        assertEquals(1, imported.skippedReports)
    }

    @Test fun `version 2 rejected`() {
        try {
            BlockListTransfer.importJson("{\"version\":2}")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("unsupported blocklist version", e.message)
        }
    }

    @Test fun `fractional version is not accepted as schema v1`() {
        try {
            BlockListTransfer.importJson("{\"version\":1.5,\"prefixes\":[]}")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("unsupported blocklist version", e.message)
        }
    }

    @Test fun `duplicate version key is rejected, not silently overwritten`() {
        // MiniJson used to keep the LAST value for a repeated key, so this
        // document imported as version 1 while a first-wins reader sees
        // version 2 — the same text flipped verdicts with key order
        // ({"version":1,"version":2} was rejected). Ambiguous input is
        // rejected outright, like every other malformed document.
        try {
            BlockListTransfer.importJson("{\"version\":2,\"version\":1}")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("invalid JSON", e.message)
        }
    }

    @Test fun `duplicate key with identical values is still rejected`() {
        try {
            MiniJson.parse("{\"version\":1,\"version\":1}")
            fail("expected JsonException")
        } catch (e: MiniJson.JsonException) {
            assertEquals("invalid JSON: duplicate key \"version\"", e.message)
        }
    }

    @Test fun `duplicate key inside a prefix object is rejected`() {
        // Last-wins used to import prefix 0900 and silently drop 0800.
        try {
            BlockListTransfer.importJson(
                "{\"version\":1,\"prefixes\":[{\"prefix\":\"0800\",\"prefix\":\"0900\",\"scope\":\"national\"}]}"
            )
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("invalid JSON", e.message)
        }
    }

    @Test fun `non RFC 8259 number lexemes are rejected`() {
        for (lexeme in listOf("01", "+1", "1.", ".5", "-.5", "007")) {
            try {
                MiniJson.parse(lexeme)
                fail("expected JsonException for $lexeme")
            } catch (e: MiniJson.JsonException) {
                assertEquals("invalid JSON: bad number", e.message)
            }
        }
    }

    @Test fun `numbers that overflow to non finite values are rejected`() {
        for (lexeme in listOf("1e999", "-1e999")) {
            try {
                MiniJson.parse(lexeme)
                fail("expected JsonException for $lexeme")
            } catch (e: MiniJson.JsonException) {
                assertEquals("invalid JSON: bad number", e.message)
            }
        }
    }

    @Test fun `stringify rejects non finite numbers`() {
        for (value in listOf(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN)) {
            try {
                MiniJson.stringify(value)
                fail("expected JsonException for $value")
            } catch (e: MiniJson.JsonException) {
                assertEquals("invalid JSON: non-finite number", e.message)
            }
        }
    }

    @Test fun `valid JSON numbers keep their current parse and stringify behaviour`() {
        assertParsedNumber("0", 0.0, "0")
        assertParsedNumber("-0", -0.0, "0")
        assertEquals(
            java.lang.Double.doubleToRawLongBits(-0.0),
            java.lang.Double.doubleToRawLongBits(MiniJson.parse("-0") as Double),
        )
        assertParsedNumber("1.5", 1.5, "1.5")
        assertParsedNumber("1e3", 1000.0, "1000")
        assertParsedNumber("9007199254740993", 9.007199254740992E15, "9.007199254740992E15")
    }

    private fun assertParsedNumber(input: String, expected: Double, expectedOutput: String) {
        val parsed = MiniJson.parse(input)
        assertTrue(parsed is Double)
        assertEquals(expected, parsed as Double, 0.0)
        assertEquals(expectedOutput, MiniJson.stringify(parsed))
    }

    @Test fun `junk rejected`() {
        try {
            BlockListTransfer.importJson("not json")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("invalid JSON", e.message)
        }
    }

    @Test fun `deeply nested JSON is rejected as JsonException`() {
        val deepJson = "{\"a\":" + "[".repeat(100) + "0" + "]".repeat(100) + "}"
        try {
            MiniJson.parse(deepJson)
            fail("expected JsonException")
        } catch (e: MiniJson.JsonException) {
            assertEquals("invalid JSON: maximum nesting depth exceeded", e.message)
        }
    }

    @Test fun `deeply nested JSON is invalid input to both import paths`() {
        val deepJson = "{\"a\":" + "[".repeat(100) + "0" + "]".repeat(100) + "}"
        try {
            BlockListTransfer.importJson(deepJson)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("invalid JSON", e.message)
        }
        try {
            BlockListTransfer.importText(deepJson)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("invalid JSON", e.message)
        }
    }

    @Test fun `ordinary schema v1 nesting stays within the depth limit`() {
        val imported = BlockListTransfer.importJson(
            """{"version":1,"prefixes":[{"prefix":"0800","scope":"national"}],""" +
                """"blockExact":["+819012345678"]}"""
        )
        assertEquals(listOf(PrefixRule("0800", PrefixRule.SCOPE_NATIONAL)), imported.prefixRules)
        assertEquals(listOf("+819012345678"), imported.blockExact)
    }

    @Test fun `blockExact over the entry cap is rejected outright`() {
        try {
            BlockListTransfer.importJson(jsonWithBlockExact(BlockListTransfer.MAX_BLOCK_EXACT + 1))
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("too many entries", e.message)
        }
    }

    @Test fun `blockExact at the entry cap is accepted`() {
        val imported = BlockListTransfer.importJson(jsonWithBlockExact(BlockListTransfer.MAX_BLOCK_EXACT))
        assertEquals(BlockListTransfer.MAX_BLOCK_EXACT, imported.blockExact.size)
    }

    @Test fun `prefixes over the entry cap are rejected outright`() {
        try {
            BlockListTransfer.importJson(jsonWithPrefixes(BlockListTransfer.MAX_PREFIXES + 1))
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("too many entries", e.message)
        }
    }

    @Test fun `export of an over cap rule list carries every rule and re-import rejects it loudly`() {
        // An over-cap store (legacy data — the write gate cannot produce
        // one) exports in full: exportJson takes the engine's list as-is,
        // so no rule is dropped on the way out either. Re-importing that
        // export hits the entry cap and fails with an explicit error the
        // user sees, never a silent partial import.
        val rules = (0 until 250).map {
            PrefixRule("0%03d".format(it), PrefixRule.SCOPE_NATIONAL)
        }
        val json = BlockListTransfer.exportJson(rules)
        val parsed = MiniJson.parse(json) as Map<*, *>
        assertEquals(250, (parsed["prefixes"] as List<*>).size)
        try {
            BlockListTransfer.importJson(json)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("too many entries", e.message)
        }
    }

    @Test fun `imported prefix rules at the cap all fit in an empty store`() {
        val imported = BlockListTransfer.importJson(jsonWithPrefixes(BlockListTransfer.MAX_PREFIXES))
        val prefs = FakePrefs()
        var added = 0
        for (rule in imported.prefixRules) {
            if (PrefixBlockStore.add(prefs, rule)) added++
        }
        assertEquals(imported.prefixRules.size, added)
    }

    private fun jsonWithPrefixes(count: Int): String {
        val entries = StringBuilder()
        for (i in 0 until count) {
            if (i > 0) entries.append(',')
            entries.append("{\"prefix\":\"0").append("%05d".format(i)).append("\",\"scope\":\"national\"}")
        }
        return "{\"version\":1,\"prefixes\":[$entries]}"
    }

    @Test fun `exact import cap leaves room for both stored number variants`() {
        val slotsPerImportedNumber = phoneVariants("+819012345678", "81").size
        assertTrue(BlockListTransfer.MAX_BLOCK_EXACT * slotsPerImportedNumber <= SpamCache.MAX_ENTRIES)
    }

    private fun jsonWithBlockExact(count: Int): String {
        val entries = StringBuilder()
        for (i in 0 until count) {
            if (i > 0) entries.append(',')
            entries.append("\"+81").append(100_000_000 + i).append('"')
        }
        return "{\"version\":1,\"blockExact\":[$entries]}"
    }

    @Test fun `malformed entries are filtered, not fatal`() {
        val imported = BlockListTransfer.importJson(
            """{"version":1,"allow":["+811",42,null],"blockExact":["+819012345678","09012345678","+811","110"],""" +
                """"prefixes":[{"prefix":"0800","scope":"national"},{"prefix":1,"scope":"x"},null,""" +
                """{"prefix":"1234","scope":"national"},{"prefix":"8190","scope":"e164"}],""" +
                """"reports":[{"number":"+811"},{"nope":true}]}"""
        )
        // Only the well-formed E.164 exact number survives: domestic form,
        // too-short, and short-code entries are dropped by the E.164 bar.
        assertEquals(listOf("+819012345678"), imported.blockExact)
        assertEquals(
            listOf(
                PrefixRule("0800", PrefixRule.SCOPE_NATIONAL),
                PrefixRule("8190", PrefixRule.SCOPE_E164),
            ),
            imported.prefixRules,
        )
        assertEquals(3, imported.skippedAllow)
        assertEquals(2, imported.skippedReports)
    }

    @Test fun `short emergency form in blockExact is dropped`() {
        val imported = BlockListTransfer.importJson(
            """{"version":1,"blockExact":["+81110"]}"""
        )
        assertTrue(imported.blockExact.isEmpty())
    }

    @Test fun `police and tax numbers in json are kept ringing and counted`() {
        val imported = BlockListTransfer.importJson(
            """{"version":1,"blockExact":["+81335814321","+81352533111","+819012345678"]}"""
        )
        // The ordinary number is imported; the police and tax-office
        // numbers stay out of SpamCache so the warn-but-ring lane can ring.
        assertEquals(listOf("+819012345678"), imported.blockExact)
        assertEquals(2, imported.skippedProtected)
    }

    @Test fun `duplicate entries collapse`() {
        val imported = BlockListTransfer.importJson(
            """{"version":1,"blockExact":["+819012345678","+819012345678"],""" +
                """"prefixes":[{"prefix":"0800","scope":"national"},{"prefix":"0800","scope":"national"}]}"""
        )
        assertEquals(listOf("+819012345678"), imported.blockExact)
        assertEquals(listOf(PrefixRule("0800", PrefixRule.SCOPE_NATIONAL)), imported.prefixRules)
    }

    // --- Plain-text paste (importText) -------------------------------------

    @Test fun `pasted message yields its numbers in every common written form`() {
        val message = """
            母が今朝 03-1234-5678 から「還付金がある」と電話を受けました。
            ほかに 090（1111）2222、０８０－３３３３－４４４４、+81 70 5555 6666、
            ＋８１ ８０ １２３４ ５６７８、0120.123.456 にも注意。日付 2026-11-19、〒540-8540、123,456円 は番号ではない。
        """.trimIndent()
        val imported = BlockListTransfer.importText(message)
        assertEquals(
            listOf("0312345678", "09011112222", "08033334444", "+817055556666", "+818012345678", "0120123456"),
            imported.blockExact,
        )
        assertTrue(imported.prefixRules.isEmpty())
        assertEquals(0, imported.skippedProtected)
    }

    @Test fun `a date written right before a number does not swallow it`() {
        val imported = BlockListTransfer.importText("2026-11-19 03-1234-5678")
        assertEquals(listOf("0312345678"), imported.blockExact)
    }

    @Test fun `police and tax numbers in a pasted notice are kept ringing and counted`() {
        // An anti-fraud notice prints the police's own number. Spam cache
        // (Layer 6) outranks the warn-but-ring lane (Layer 9), so blocking
        // it would silence a real officer's call.
        val notice = "警視庁 03-3581-4321 / 国税庁 +81 3 5253 3111 を名乗る詐欺に注意。犯行番号: 050-1234-5678"
        val imported = BlockListTransfer.importText(notice)
        assertEquals(listOf("05012345678"), imported.blockExact)
        assertEquals(2, imported.skippedProtected)
    }

    @Test fun `emergency and short codes in text are never picked up`() {
        try {
            BlockListTransfer.importText("110 番、119 番、#9110、188 に相談")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("no phone numbers", e.message)
        }
    }

    @Test fun `plain text numbers over the exact cap are rejected outright`() {
        val text = buildString {
            for (i in 0..BlockListTransfer.MAX_BLOCK_EXACT) {
                append("090").append("%08d".format(i)).append(' ')
            }
        }
        try {
            BlockListTransfer.importText(text)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("too many entries", e.message)
        }
    }

    @Test fun `repeated number in text collapses`() {
        val imported = BlockListTransfer.importText("090-1111-2222 と 09011112222 は同じ")
        assertEquals(listOf("09011112222"), imported.blockExact)
    }

    @Test fun `schema v1 still goes through the strict JSON path`() {
        val imported = BlockListTransfer.importText(
            """  {"version":1,"blockExact":["+819012345678"],"prefixes":[{"prefix":"0800","scope":"national"}]}"""
        )
        assertEquals(listOf("+819012345678"), imported.blockExact)
        assertEquals(listOf(PrefixRule("0800", PrefixRule.SCOPE_NATIONAL)), imported.prefixRules)
        try {
            BlockListTransfer.importText("{ broken")
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertEquals("invalid JSON", e.message)
        }
    }
}
