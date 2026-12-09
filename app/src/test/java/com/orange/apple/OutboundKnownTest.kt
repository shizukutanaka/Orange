package com.orange.apple

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins for [OutboundKnown], the single bounded write path for the
 * outbound-known set (KEY_OUTBOUND).
 *
 * The defect this guards: the set has three writers, and before
 * OutboundKnown the bound (MAX_OUTBOUND_ENTRIES) was applied per
 * writer — the two dial paths trimmed, RestoreReceiver did not, so
 * restores alone could hold the set above the bound indefinitely
 * (measured against the verbatim pre-fix bodies: a full set plus one
 * restore-style add left MAX+1 entries, while a dial-style add stayed
 * at MAX). Every writer now funnels through here.
 */
class OutboundKnownTest {

    private fun outbound(p: FakePrefs): Set<String> =
        p.getStringSet(SilentBlockerService.KEY_OUTBOUND, mutableSetOf()).orEmpty()

    private fun filledPrefs(): FakePrefs {
        val p = FakePrefs()
        val full = (0 until SilentBlockerService.MAX_OUTBOUND_ENTRIES)
            .map { "hash%04d".format(it) }.toMutableSet()
        p.edit().putStringSet(SilentBlockerService.KEY_OUTBOUND, full).apply()
        return p
    }

    @Test fun add_stores_the_salted_hash_not_the_plaintext() {
        val p = FakePrefs()
        OutboundKnown.add(p, "+819012345678")
        val set = outbound(p)
        assertEquals(1, set.size)
        assertTrue(set.contains(SpamCache.hash(p, "+819012345678")))
        assertFalse(set.contains("+819012345678"))
    }

    @Test fun add_is_idempotent_for_a_duplicate_number() {
        val p = FakePrefs()
        OutboundKnown.add(p, "+819012345678")
        OutboundKnown.add(p, "+819012345678")
        assertEquals(1, outbound(p).size)
    }

    @Test fun add_ignores_an_empty_number() {
        val p = FakePrefs()
        OutboundKnown.add(p, "")
        assertTrue(outbound(p).isEmpty())
    }

    @Test fun add_keeps_the_set_at_the_cap() {
        val p = FakePrefs()
        repeat(SilentBlockerService.MAX_OUTBOUND_ENTRIES + 10) { i ->
            OutboundKnown.add(p, "+8190000%04d".format(i))
        }
        assertEquals(SilentBlockerService.MAX_OUTBOUND_ENTRIES, outbound(p).size)
    }

    // Regression pin for the restore path: a full set plus one more
    // restored hash must end at the cap, not above it. Which specific
    // hash is evicted is not asserted — eviction order is arbitrary.
    @Test fun addHash_keeps_a_full_set_at_the_cap() {
        val p = filledPrefs()
        OutboundKnown.addHash(p, "hash-restored")
        assertEquals(SilentBlockerService.MAX_OUTBOUND_ENTRIES, outbound(p).size)
    }

    @Test fun addHash_records_the_hash_below_the_cap() {
        val p = FakePrefs()
        OutboundKnown.addHash(p, "hash-restored")
        assertTrue(outbound(p).contains("hash-restored"))
    }

    @Test fun addHash_is_idempotent_for_a_duplicate_hash() {
        val p = FakePrefs()
        OutboundKnown.addHash(p, "hash-restored")
        OutboundKnown.addHash(p, "hash-restored")
        assertEquals(1, outbound(p).size)
    }
}
