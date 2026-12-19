package com.orange.apple

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpamCacheTest {

    @Test fun add_new_number_returns_true() {
        val p = FakePrefs()
        assertTrue(SpamCache.add(p, "+111"))
    }

    @Test fun add_existing_number_returns_false() {
        val p = FakePrefs()
        SpamCache.add(p, "+111")
        assertFalse(SpamCache.add(p, "+111"))
    }

    @Test fun contains_reflects_adds() {
        val p = FakePrefs()
        SpamCache.add(p, "+111")
        SpamCache.add(p, "+222")
        assertTrue(SpamCache.contains(p, "+111"))
        assertTrue(SpamCache.contains(p, "+222"))
        assertFalse(SpamCache.contains(p, "+333"))
    }

    @Test fun remove_works() {
        val p = FakePrefs()
        SpamCache.add(p, "+111")
        assertTrue(SpamCache.remove(p, "+111"))
        assertFalse(SpamCache.contains(p, "+111"))
    }

    @Test fun stored_values_are_hashed_not_plaintext() {
        // Privacy guarantee: the plaintext number must NEVER appear on disk.
        val p = FakePrefs()
        SpamCache.add(p, "+819012345678")
        val stored = SpamCache.snapshot(p)
        assertFalse("plaintext number leaked", "+819012345678" in stored)
        // The stored value is the salted SHA-256 hash (64 hex chars)
        val h = SpamCache.hash(p, "+819012345678")
        assertTrue(h in stored)
        assertEquals(64, h.length)
        assertNotEquals("+819012345678", h)
    }

    @Test fun hash_is_deterministic_within_install() {
        val p = FakePrefs()
        assertEquals(SpamCache.hash(p, "+111"), SpamCache.hash(p, "+111"))
        assertNotEquals(SpamCache.hash(p, "+111"), SpamCache.hash(p, "+222"))
    }

    @Test fun salt_differs_across_installs() {
        // Two independent installs (separate prefs) salt differently, so the
        // same number hashes to different values — defeats precomputation.
        val a = FakePrefs()
        val b = FakePrefs()
        assertNotEquals(SpamCache.hash(a, "+819012345678"),
                        SpamCache.hash(b, "+819012345678"))
    }

    @Test fun empty_number_not_added() {
        val p = FakePrefs()
        assertFalse(SpamCache.add(p, ""))
        assertFalse(SpamCache.contains(p, ""))
    }

    @Test fun exceeds_max_evicts_oldest() {
        val p = FakePrefs()
        repeat(SpamCache.MAX_ENTRIES + 5) { i ->
            SpamCache.add(p, "+$i")
        }
        assertEquals(SpamCache.MAX_ENTRIES, SpamCache.snapshot(p).size)
        // Oldest 5 should have been evicted
        assertFalse(SpamCache.contains(p, "+0"))
        assertFalse(SpamCache.contains(p, "+4"))
        assertTrue(SpamCache.contains(p, "+${SpamCache.MAX_ENTRIES + 4}"))
    }

    @Test fun contains_is_format_sensitive_hash_depends_on_exact_string() {
        // SpamCache hashes the exact number string. A number blocked in domestic form
        // ("09012345678") produces a different hash than its E.164 form ("+819012345678").
        // Callers (screenIncoming) must check all phoneVariants() to catch cross-format hits.
        val p = FakePrefs()
        SpamCache.add(p, "09012345678")            // blocked as domestic
        assertTrue(SpamCache.contains(p, "09012345678"))   // same form: hit
        assertFalse(SpamCache.contains(p, "+819012345678")) // E.164 form: miss (different hash)
        // The adapter fixes this by adding ALL variants to the cache on block,
        // and by checking ALL variants on lookup. Verify that adding the E.164 variant
        // also causes the domestic form to be a hit.
        SpamCache.add(p, "+819012345678")           // add E.164 variant too
        assertTrue(SpamCache.contains(p, "+819012345678")) // now both forms hit
        assertTrue(SpamCache.contains(p, "09012345678"))
    }

    @Test fun concurrent_add_does_not_corrupt_cache() {
        // Verifies that @Synchronized prevents lost-update races when two
        // threads add different numbers simultaneously.  Without the annotation
        // both threads could read the same snapshot, produce divergent writes,
        // and the second write would silently clobber the first.
        val p = FakePrefs()
        val numbers = (1..20).map { "+$it" }
        val threads = numbers.map { n ->
            Thread { SpamCache.add(p, n) }.also { it.start() }
        }
        threads.forEach { it.join(2_000) }

        // All 20 distinct numbers must be present (none lost to a race).
        numbers.forEach { n ->
            assertTrue("$n missing after concurrent adds", SpamCache.contains(p, n))
        }
    }

    // --- Expiry (FEATURE_AUDIT §1-8) -----------------------------------------
    // Situational judgements expire so a reassigned number stops being silenced
    // for its new owner; permanent properties and explicit user intent do not.

    private val t0 = 1_700_000_000_000L

    @Test fun expiring_entry_still_matches_before_its_ttl() {
        val p = FakePrefs()
        SpamCache.add(p, "+819012345678", expiring = true, nowMs = t0)
        val justBefore = t0 + SpamCache.DEFAULT_TTL_MS - 1
        assertTrue(SpamCache.contains(p, "+819012345678", justBefore))
    }

    @Test fun expiring_entry_stops_matching_after_its_ttl() {
        val p = FakePrefs()
        SpamCache.add(p, "+819012345678", expiring = true, nowMs = t0)
        val after = t0 + SpamCache.DEFAULT_TTL_MS + 1
        assertFalse(SpamCache.contains(p, "+819012345678", after))
    }

    @Test fun non_expiring_entry_survives_far_beyond_the_ttl() {
        // DOMESTIC_SPOOF / user intent: a number that violates the numbering plan
        // still violates it next year, so it must never age out.
        val p = FakePrefs()
        SpamCache.add(p, "+819012345678", expiring = false, nowMs = t0)
        val muchLater = t0 + SpamCache.DEFAULT_TTL_MS * 10
        assertTrue(SpamCache.contains(p, "+819012345678", muchLater))
    }

    @Test fun default_add_is_permanent() {
        // The no-arg overload must keep the historical never-expires behaviour,
        // so existing call sites are unchanged by the new parameter.
        val p = FakePrefs()
        SpamCache.add(p, "+819012345678")
        assertTrue(SpamCache.contains(p, "+819012345678", t0 + SpamCache.DEFAULT_TTL_MS * 10))
    }

    @Test fun expiry_prunes_the_entry_from_the_stored_set() {
        // Expiry must actually shrink the file, not just hide the hit — that is
        // half the point (FEATURE_AUDIT §1-10: cache size drives the hot-path cost).
        val p = FakePrefs()
        SpamCache.add(p, "+819012345678", expiring = true, nowMs = t0)
        assertEquals(1, SpamCache.snapshot(p).size)
        SpamCache.contains(p, "+81900000000", t0 + SpamCache.DEFAULT_TTL_MS + 1)
        assertEquals(0, SpamCache.snapshot(p).size)
    }

    @Test fun pruning_keeps_permanent_entries_and_drops_only_expired_ones() {
        val p = FakePrefs()
        SpamCache.add(p, "+81permanent", expiring = false, nowMs = t0)
        SpamCache.add(p, "+81expiring", expiring = true, nowMs = t0)
        val after = t0 + SpamCache.DEFAULT_TTL_MS + 1
        assertFalse(SpamCache.contains(p, "+81expiring", after))
        assertTrue(SpamCache.contains(p, "+81permanent", after))
        assertEquals(1, SpamCache.snapshot(p).size)
    }

    @Test fun backward_clock_does_not_expire_an_entry_early() {
        // Safe direction: keep silencing rather than un-blocking a scammer
        // because the device clock moved backwards.
        val p = FakePrefs()
        SpamCache.add(p, "+819012345678", expiring = true, nowMs = t0)
        assertTrue(SpamCache.contains(p, "+819012345678", t0 - 1_000_000))
    }

    @Test fun remove_works_on_an_expiring_entry() {
        // Restore must clear the entry regardless of which storage form it uses;
        // the token carries an expiry suffix, so a raw-hash match would miss it.
        val p = FakePrefs()
        SpamCache.add(p, "+819012345678", expiring = true, nowMs = t0)
        assertTrue(SpamCache.remove(p, "+819012345678", t0))
        assertFalse(SpamCache.contains(p, "+819012345678", t0))
        assertEquals(0, SpamCache.snapshot(p).size)
    }

    @Test fun expiry_storage_form_is_interpreted_strictly() {
        // Upgrade path: an install that predates expiry support has bare hashes
        // in KEY_ORDER. Those must keep working and must never be treated as
        // expired (no migration step, no silent data loss).
        val p = FakePrefs()
        val number = "+819012345678"
        val h = SpamCache.hash(p, number)
        p.edit().putStringSet("spam", mutableSetOf(h)).putString("spam_order", h).apply()
        assertTrue(SpamCache.contains(p, number, t0 + SpamCache.DEFAULT_TTL_MS * 10))

        // The writer emits either that bare hash (permanent) or hash|digits
        // (expiring). A corrupted suffix is neither: treating it as a bare
        // hash silently upgrades one temporary, automatic block into a
        // permanent one. Malformed storage must be dropped instead.
        p.edit().putString("spam_order", "$h|not-a-timestamp").apply()
        assertFalse(SpamCache.contains(p, number, t0))
        assertEquals(0, SpamCache.snapshot(p).size)
        assertEquals("", p.getString("spam_order", ""))
    }

    // --- Load-side bound re-application --------------------------------------
    // The write path caps the cache at MAX_ENTRIES, but raw prefs written by
    // anything else (legacy build, partial write, corruption) are read back
    // through contains()/snapshot(), so the bound must hold there too.

    @Test fun oversized_raw_store_is_pruned_to_max_on_read_keeping_newest() {
        val p = FakePrefs()
        val n = SpamCache.MAX_ENTRIES + 5
        val hashes = (0 until n).map { SpamCache.hash(p, "+$it") }
        p.edit().putStringSet("spam", hashes.toMutableSet())
            .putString("spam_order", hashes.joinToString(" ")).apply()
        assertEquals(n, SpamCache.snapshot(p).size) // raw state really is oversized
        // A read (the screening path) re-applies the bound, newest kept.
        assertTrue(SpamCache.contains(p, "+${n - 1}"))
        assertEquals(SpamCache.MAX_ENTRIES, SpamCache.snapshot(p).size)
        assertFalse(SpamCache.contains(p, "+0"))
        assertTrue(SpamCache.contains(p, "+${n - 1}"))
    }

    @Test fun hash_in_set_but_missing_from_order_is_dropped_on_read() {
        // Partial-write corruption: the hash is in the membership set but not
        // in the eviction order, so no write path could ever evict it and the
        // cache would stay at/above the cap forever. A read must repair it.
        val p = FakePrefs()
        val n = SpamCache.MAX_ENTRIES
        val hashes = (0 until n).map { SpamCache.hash(p, "+$it") }
        p.edit().putStringSet("spam", hashes.toMutableSet())
            .putString("spam_order", hashes.drop(1).joinToString(" ")).apply()
        assertEquals(n, SpamCache.snapshot(p).size) // orphan present in raw state
        assertTrue(SpamCache.contains(p, "+1")) // any read triggers the repair
        assertEquals(n - 1, SpamCache.snapshot(p).size)
        assertFalse(SpamCache.contains(p, "+0"))
    }

    @Test fun add_does_not_leave_cache_above_max_when_an_orphan_is_present() {
        val p = FakePrefs()
        val n = SpamCache.MAX_ENTRIES
        val hashes = (0 until n).map { SpamCache.hash(p, "+$it") }
        p.edit().putStringSet("spam", hashes.toMutableSet())
            .putString("spam_order", hashes.drop(1).joinToString(" ")).apply()
        repeat(5) { SpamCache.add(p, "+new$it") }
        assertEquals(SpamCache.MAX_ENTRIES, SpamCache.snapshot(p).size)
        assertFalse(SpamCache.contains(p, "+0"))
        assertTrue(SpamCache.contains(p, "+new4"))
    }

    // --- remove() must leave the two keys consistent, like add() does -------
    // add() derives the written set from the order list. remove() used to
    // patch the raw set instead, so a remove preserved every hash the order
    // no longer carried — orphans, expired entries, over-cap excess — and
    // the two keys stayed in disagreement until a later read repaired them.

    @Test fun remove_purges_orphan_hashes_from_the_written_set() {
        // Partial-write corruption: hashes[0] is in the set but not in the
        // order. It is not the number being removed, but a mutation must not
        // preserve it — the written set is exactly the order's hashes.
        val p = FakePrefs()
        val hashes = (0..2).map { SpamCache.hash(p, "+$it") }
        p.edit().putStringSet("spam", hashes.toMutableSet())
            .putString("spam_order", hashes.drop(1).joinToString(" ")).apply()
        assertTrue(SpamCache.remove(p, "+1"))
        assertEquals(setOf(hashes[2]), SpamCache.snapshot(p))
        assertFalse(SpamCache.contains(p, "+0"))
    }

    @Test fun remove_does_not_preserve_expired_hashes_in_the_set() {
        val p = FakePrefs()
        SpamCache.add(p, "+81expiring", expiring = true, nowMs = t0)
        SpamCache.add(p, "+81permanent", expiring = false, nowMs = t0)
        val after = t0 + SpamCache.DEFAULT_TTL_MS + 1
        assertTrue(SpamCache.remove(p, "+81permanent", after))
        // The expired entry's token is gone from the order; its hash must
        // not linger in the set either.
        assertEquals(0, SpamCache.snapshot(p).size)
    }

    @Test fun remove_reapplies_the_cap_to_the_written_set() {
        val p = FakePrefs()
        val n = SpamCache.MAX_ENTRIES + 5
        val hashes = (0 until n).map { SpamCache.hash(p, "+$it") }
        p.edit().putStringSet("spam", hashes.toMutableSet())
            .putString("spam_order", hashes.joinToString(" ")).apply()
        assertTrue(SpamCache.remove(p, "+0"))
        assertEquals(SpamCache.MAX_ENTRIES, SpamCache.snapshot(p).size)
        // Set and order agree: every stored hash is in the eviction order.
        val orderHashes = (p.getString("spam_order", "") ?: "")
            .split(' ').filter { it.isNotBlank() }
            .map { it.substringBefore('|') }.toSet()
        assertEquals(orderHashes, SpamCache.snapshot(p))
    }

    @Test fun same_cardinality_set_order_mismatch_is_repaired_on_read() {
        val p = FakePrefs()
        val hashes = (0..2).map { SpamCache.hash(p, "+$it") }
        p.edit().putStringSet("spam", mutableSetOf(hashes[1], hashes[2]))
            .putString("spam_order", "${hashes[0]} ${hashes[1]}").apply()
        assertEquals(2, SpamCache.snapshot(p).size)
        assertTrue(SpamCache.contains(p, "+1", t0))
        assertEquals(setOf(hashes[1]), SpamCache.snapshot(p))
        assertEquals(hashes[1], p.getString("spam_order", ""))
    }

    @Test fun expiry_pruning_does_not_resurrect_order_only_hashes() {
        val p = FakePrefs()
        val orderOnly = SpamCache.hash(p, "+order-only")
        val expiring = SpamCache.hash(p, "+expiring")
        val expiredToken = "$expiring|${t0 - 1}"
        p.edit().putStringSet("spam", mutableSetOf(expiring))
            .putString("spam_order", "$orderOnly $expiredToken").apply()
        assertFalse(SpamCache.contains(p, "+unrelated", t0))
        assertEquals(emptySet<String>(), SpamCache.snapshot(p))
        assertEquals("", p.getString("spam_order", ""))
    }
}
