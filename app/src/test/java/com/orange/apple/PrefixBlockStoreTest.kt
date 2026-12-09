package com.orange.apple

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Store behaviour for the ported prefix rules (see PrefixRules.kt). */
class PrefixBlockStoreTest {

    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        prefs = FakePrefs()
    }

    private val national = PrefixRule("0800", PrefixRule.SCOPE_NATIONAL)
    private val e164 = PrefixRule("8190", PrefixRule.SCOPE_E164)

    @Test fun `add and list round trip`() {
        assertTrue(PrefixBlockStore.add(prefs, national))
        assertTrue(PrefixBlockStore.add(prefs, e164))
        assertEquals(listOf(national, e164), PrefixBlockStore.listForEngine(prefs))
        // Display order is newest first.
        assertEquals(listOf(e164, national), PrefixBlockStore.list(prefs))
    }

    @Test fun `duplicate add is idempotent`() {
        assertTrue(PrefixBlockStore.add(prefs, national))
        assertTrue(PrefixBlockStore.add(prefs, national))
        assertEquals(listOf(national), PrefixBlockStore.listForEngine(prefs))
    }

    @Test fun `different scope rules are distinct rules`() {
        // A canonical cross-scope pair cannot carry the same digits: national
        // must start with 0 and e164 must not. Scope distinctness is therefore
        // exercised with two canonical rules.
        val asNational = PrefixRule("0800", PrefixRule.SCOPE_NATIONAL)
        val asE164 = PrefixRule("8190", PrefixRule.SCOPE_E164)
        PrefixBlockStore.add(prefs, asNational)
        PrefixBlockStore.add(prefs, asE164)
        assertEquals(2, PrefixBlockStore.listForEngine(prefs).size)
    }

    @Test fun `load drops non-canonical tokens and collapses duplicates`() {
        // Write the storage representation directly: corrupted or legacy prefs
        // must not revive rules that can never match an engine number.
        prefs.edit().putString(
            "prefix_rules",
            "n1234 e0123 n0800123456789012 n0800 n0800 e8190"
        ).apply()

        assertEquals(listOf(national, e164), PrefixBlockStore.listForEngine(prefs))
    }

    @Test fun `remove deletes only the named rule`() {
        PrefixBlockStore.add(prefs, national)
        PrefixBlockStore.add(prefs, e164)
        PrefixBlockStore.remove(prefs, national)
        assertEquals(listOf(e164), PrefixBlockStore.listForEngine(prefs))
    }

    @Test fun `remove of absent rule is a no-op`() {
        PrefixBlockStore.remove(prefs, national)
        assertEquals(emptyList<PrefixRule>(), PrefixBlockStore.listForEngine(prefs))
    }

    @Test fun `add returns false at the cap instead of evicting`() {
        // Fill to the cap with distinct rules (national scope, 4 digits).
        for (i in 0 until 200) {
            val rule = PrefixRule("0%03d".format(i), PrefixRule.SCOPE_NATIONAL)
            assertTrue(PrefixBlockStore.add(prefs, rule))
        }
        assertFalse(PrefixBlockStore.add(prefs, PrefixRule("0999", PrefixRule.SCOPE_NATIONAL)))
        assertEquals(200, PrefixBlockStore.listForEngine(prefs).size)
    }

    @Test fun `load keeps oversized stored rules instead of dropping any`() {
        // 201 valid stored rules — one over the cap. Unlike the eviction
        // stores, load must not trim this down: dropping a stored block
        // rule silently un-blocks a range the user believes is blocked.
        // Every rule stays in force for the engine and on display.
        val tokens = (0..200).joinToString(" ") { "n" + "0%03d".format(it) }
        prefs.edit().putString("prefix_rules", tokens).apply()

        assertEquals(201, PrefixBlockStore.listForEngine(prefs).size)
        assertEquals(201, PrefixBlockStore.list(prefs).size)
        assertEquals(
            PrefixRule("0000", PrefixRule.SCOPE_NATIONAL),
            PrefixBlockStore.listForEngine(prefs).first()
        )
        assertEquals(
            PrefixRule("0200", PrefixRule.SCOPE_NATIONAL),
            PrefixBlockStore.listForEngine(prefs).last()
        )
    }

    @Test fun `oversized store refuses new rules until removals bring it under the cap`() {
        val tokens = (0..200).joinToString(" ") { "n" + "0%03d".format(it) }
        prefs.edit().putString("prefix_rules", tokens).apply()
        val newRule = PrefixRule("0999", PrefixRule.SCOPE_NATIONAL)

        // The cap is a gate, not an eviction: new rules are refused while
        // the store is at or over the cap, and re-adding a stored rule is
        // still an idempotent success.
        assertFalse(PrefixBlockStore.add(prefs, newRule))
        assertTrue(
            PrefixBlockStore.add(prefs, PrefixRule("0000", PrefixRule.SCOPE_NATIONAL))
        )

        // Removals walk the store back: at exactly the cap a new rule is
        // still refused, one more removal re-opens the gate, and the save
        // persists the converged size.
        PrefixBlockStore.remove(prefs, PrefixRule("0000", PrefixRule.SCOPE_NATIONAL))
        assertEquals(200, PrefixBlockStore.listForEngine(prefs).size)
        assertFalse(PrefixBlockStore.add(prefs, newRule))
        PrefixBlockStore.remove(prefs, PrefixRule("0001", PrefixRule.SCOPE_NATIONAL))
        assertTrue(PrefixBlockStore.add(prefs, newRule))
        assertEquals(200, PrefixBlockStore.listForEngine(prefs).size)
        val raw = prefs.getString("prefix_rules", "") ?: ""
        assertEquals(200, raw.split(' ').size)
    }

    @Test fun `loadOrdered keeps a well over cap store in order for engine and display`() {
        // 250 valid stored rules — well over the cap, as legacy data from a
        // build without the gate could hold. loadOrdered is the single read
        // path behind both consumers, and neither may see a trimmed list:
        // the engine consults every rule and Settings displays every rule.
        val tokens = (0 until 250).joinToString(" ") { "n" + "0%03d".format(it) }
        prefs.edit().putString("prefix_rules", tokens).apply()

        val engine = PrefixBlockStore.listForEngine(prefs)
        assertEquals(250, engine.size)
        assertEquals(PrefixRule("0000", PrefixRule.SCOPE_NATIONAL), engine.first())
        assertEquals(PrefixRule("0249", PrefixRule.SCOPE_NATIONAL), engine.last())
        val display = PrefixBlockStore.list(prefs)
        assertEquals(250, display.size)
        assertEquals(engine.asReversed(), display)
    }

    @Test fun `oversized store survives a remove and save round trip verbatim`() {
        // The no-drop property must hold across load -> save, not just
        // within one load: removing one rule from an over-cap store
        // persists every other rule, in the original order, with nothing
        // trimmed to the cap on the way out.
        val tokens = (0 until 250).joinToString(" ") { "n" + "0%03d".format(it) }
        prefs.edit().putString("prefix_rules", tokens).apply()

        PrefixBlockStore.remove(prefs, PrefixRule("0100", PrefixRule.SCOPE_NATIONAL))

        val expected = (0 until 250).filter { it != 100 }
            .joinToString(" ") { "n" + "0%03d".format(it) }
        assertEquals(expected, prefs.getString("prefix_rules", "") ?: "")
        assertEquals(249, PrefixBlockStore.listForEngine(prefs).size)
    }

    @Test fun `refused add on an oversized store leaves the stored value untouched`() {
        // A refused add must not "helpfully" rewrite the store under the
        // cap: the stored value stays byte-identical until the user
        // removes rules. Re-adding a stored rule is idempotent and also
        // writes nothing.
        val tokens = (0 until 250).joinToString(" ") { "n" + "0%03d".format(it) }
        prefs.edit().putString("prefix_rules", tokens).apply()

        assertFalse(
            PrefixBlockStore.add(prefs, PrefixRule("0999", PrefixRule.SCOPE_NATIONAL))
        )
        assertEquals(tokens, prefs.getString("prefix_rules", "") ?: "")
        assertTrue(
            PrefixBlockStore.add(prefs, PrefixRule("0007", PrefixRule.SCOPE_NATIONAL))
        )
        assertEquals(tokens, prefs.getString("prefix_rules", "") ?: "")
    }
}
