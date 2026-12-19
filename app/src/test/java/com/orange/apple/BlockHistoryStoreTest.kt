package com.orange.apple

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class BlockHistoryStoreTest {

    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        prefs = FakePrefs()
    }

    @Test
    fun `record stores entry with masked number`() {
        val now = 1_700_000_000_000L
        BlockHistoryStore.record(prefs, "09012345678", BlockReason.SPAM_CACHE, now)
        val entries = BlockHistoryStore.load(prefs, now)
        assertEquals(1, entries.size)
        assertEquals("****5678", entries[0].maskedNumber)
        assertEquals(BlockReason.SPAM_CACHE, entries[0].reason)
        assertEquals(now, entries[0].timestampMs)
    }

    @Test
    fun `manual block round-trips through record and load`() {
        // BlockReason.valueOf(parts[2]) is reflection-based string matching against
        // the serialized enum name — this guards the round trip for the newly added
        // MANUAL_BLOCK reason specifically (ManualBlock.block() writes this reason).
        val now = 1_700_000_000_000L
        BlockHistoryStore.record(prefs, "09012345678", BlockReason.MANUAL_BLOCK, now)
        val entries = BlockHistoryStore.load(prefs, now)
        assertEquals(1, entries.size)
        assertEquals(BlockReason.MANUAL_BLOCK, entries[0].reason)
    }

    @Test
    fun `load drops entries older than 30 days`() {
        val now = 1_700_000_000_000L
        val old = now - (31L * 24 * 60 * 60 * 1000)
        BlockHistoryStore.record(prefs, "09011112222", BlockReason.WITHHELD_NUMBER, old)
        val entries = BlockHistoryStore.load(prefs, now)
        assertTrue(entries.isEmpty())
    }

    @Test
    fun `record respects MAX_ENTRIES limit`() {
        val now = 1_700_000_000_000L
        repeat(BlockHistoryStore.MAX_ENTRIES + 5) { i ->
            BlockHistoryStore.record(prefs, "090000000${i % 10}", BlockReason.REPEAT_CALLER, now + i)
        }
        val entries = BlockHistoryStore.load(prefs, now + 100)
        assertTrue(entries.size <= BlockHistoryStore.MAX_ENTRIES)
    }

    @Test
    fun `short number shown in full, not masked`() {
        // PhoneNumbers.mask() DELIBERATELY shows short codes (length <= 4) in full:
        // "Short codes (110, 119, 188) are public and non-PII. Show them fully."
        // So a <=4-digit number is not masked to "****". (This input is moot in the
        // live engine — 110 is an emergency number, rings at Layer 1, and is never
        // block-recorded — but the masking contract is what's asserted here.)
        val now = 1_700_000_000_000L
        BlockHistoryStore.record(prefs, "110", BlockReason.SPAM_CACHE, now)
        val entries = BlockHistoryStore.load(prefs, now)
        assertEquals("110", entries[0].maskedNumber)
    }

    @Test
    fun `most recent entry appears first`() {
        val now = 1_700_000_000_000L
        BlockHistoryStore.record(prefs, "09011111111", BlockReason.SPAM_CACHE, now)
        BlockHistoryStore.record(prefs, "09022222222", BlockReason.REPEAT_CALLER, now + 1000)
        val entries = BlockHistoryStore.load(prefs, now + 2000)
        assertEquals(BlockReason.REPEAT_CALLER, entries[0].reason)
    }

    @Test
    fun `remove deletes entry from persistent storage`() {
        val now = 1_700_000_000_000L
        BlockHistoryStore.record(prefs, "09012345678", BlockReason.SPAM_CACHE, now)
        BlockHistoryStore.record(prefs, "08087654321", BlockReason.REPEAT_CALLER, now + 1000)
        val entries = BlockHistoryStore.load(prefs, now + 2000)
        assertEquals(2, entries.size)
        // Pass synthetic nowMs so the internal load() inside remove() uses the same
        // clock as the test — without this, System.currentTimeMillis() (~2026) is
        // years past the hardcoded 2023 timestamps, TTL evicts everything, and
        // remove() silently no-ops while the assertion still sees 2 entries.
        BlockHistoryStore.remove(prefs, entries[0], nowMs = now + 2000)
        val afterRemove = BlockHistoryStore.load(prefs, now + 2000)
        assertEquals(1, afterRemove.size)
        assertEquals(entries[1], afterRemove[0])
    }

    @Test
    fun `stored entry never contains plaintext full number`() {
        val now = 1_700_000_000_000L
        val number = "09012345678"
        BlockHistoryStore.record(prefs, number, BlockReason.SPAM_CACHE, now)
        // Read the raw SharedPreferences string — the full number must not appear.
        val raw = prefs.getString("block_history", "") ?: ""
        assertFalse("full number must not be stored in prefs", raw.contains(number))
        // The stored representation must only contain the last-4-digit mask.
        assertTrue("masked form must be present", raw.contains("5678"))
        assertFalse("digits 0–6 of number must not appear verbatim", raw.contains("090123"))
    }

    @Test
    fun `remove of absent entry is a no-op`() {
        val now = 1_700_000_000_000L
        BlockHistoryStore.record(prefs, "09012345678", BlockReason.SPAM_CACHE, now)
        val phantom = BlockHistoryStore.Entry("****9999", now, BlockReason.FOREIGN_GENERIC)
        BlockHistoryStore.remove(prefs, phantom, nowMs = now + 1000)
        val entries = BlockHistoryStore.load(prefs, now + 1000)
        assertEquals(1, entries.size)
    }

    @Test
    fun `entry at exact TTL boundary is evicted`() {
        // An entry whose age equals TTL_MS exactly should be treated as expired (>= boundary).
        val now = 1_700_000_000_000L
        val ttl = 30L * 24 * 60 * 60 * 1000
        BlockHistoryStore.record(prefs, "09012345678", BlockReason.SPAM_CACHE, now)
        // Advance clock to exactly TTL_MS after the recorded timestamp.
        val atBoundary = now + ttl
        val entries = BlockHistoryStore.load(prefs, atBoundary)
        assertTrue("entry at exact TTL boundary should be evicted", entries.isEmpty())
    }

    @Test
    fun `overflowing stored timestamp is expired rather than kept`() {
        val now = 1_700_000_000_000L
        prefs.edit()
            .putString("block_history", "****1234\t${Long.MIN_VALUE}\tSPAM_CACHE")
            .apply()

        assertTrue(BlockHistoryStore.load(prefs, now).isEmpty())
    }

    @Test
    fun `load re-applies MAX_ENTRIES to oversized raw prefs keeping newest`() {
        // record() caps on write, but the bound must also hold on read:
        // legacy or corrupted prefs can hold more valid lines than the write
        // path would ever save, and load() must not hand them all back.
        // Stored order is newest first (record() prepends), so the head of
        // the raw value is the newest entry and the tail is the oldest.
        val now = 1_700_000_000_000L
        val total = BlockHistoryStore.MAX_ENTRIES + 1
        val raw = (0 until total).joinToString("\n") { i ->
            "****${1000 + i}\t${now - i * 1000L}\tSPAM_CACHE"
        }
        prefs.edit().putString("block_history", raw).apply()
        val entries = BlockHistoryStore.load(prefs, now)
        assertEquals(BlockHistoryStore.MAX_ENTRIES, entries.size)
        // The newest entries survive; the oldest line (tail) is evicted,
        // matching record()'s "oldest entries are evicted first".
        assertEquals("****1000", entries.first().maskedNumber)
        assertEquals(
            "****${1000 + BlockHistoryStore.MAX_ENTRIES - 1}",
            entries.last().maskedNumber
        )
    }

    @Test
    fun `load of exactly MAX_ENTRIES raw lines keeps all of them`() {
        val now = 1_700_000_000_000L
        val raw = (0 until BlockHistoryStore.MAX_ENTRIES).joinToString("\n") { i ->
            "****${2000 + i}\t${now - i * 1000L}\tSPAM_CACHE"
        }
        prefs.edit().putString("block_history", raw).apply()
        val entries = BlockHistoryStore.load(prefs, now)
        assertEquals(BlockHistoryStore.MAX_ENTRIES, entries.size)
    }

    @Test
    fun `remove round trip persists the load-capped history`() {
        // load() itself does not write back, but every mutation round-trips
        // through load(): after a remove, the persisted value must reflect
        // the capped view (MAX_ENTRIES - 1 lines), not the oversized raw
        // value minus one.
        val now = 1_700_000_000_000L
        val total = BlockHistoryStore.MAX_ENTRIES + 1
        val raw = (0 until total).joinToString("\n") { i ->
            "****${3000 + i}\t${now - i * 1000L}\tSPAM_CACHE"
        }
        prefs.edit().putString("block_history", raw).apply()
        val entries = BlockHistoryStore.load(prefs, now)
        BlockHistoryStore.remove(prefs, entries[0], nowMs = now)
        val persisted = prefs.getString("block_history", "") ?: ""
        assertEquals(
            BlockHistoryStore.MAX_ENTRIES - 1,
            persisted.split('\n').filter { it.isNotBlank() }.size
        )
    }

    @Test
    fun `entry one millisecond before TTL boundary is kept`() {
        val now = 1_700_000_000_000L
        val ttl = 30L * 24 * 60 * 60 * 1000
        BlockHistoryStore.record(prefs, "09012345678", BlockReason.SPAM_CACHE, now)
        val justBefore = now + ttl - 1
        val entries = BlockHistoryStore.load(prefs, justBefore)
        assertEquals("entry just inside TTL should survive", 1, entries.size)
    }
}
