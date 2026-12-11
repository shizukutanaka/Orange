package com.orange.apple

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class AllowSuffixStoreTest {

    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        prefs = FakePrefs()
    }

    @Test
    fun `allowed number matches by suffix`() {
        AllowSuffixStore.allow(prefs, "****5678")
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09012345678"))
    }

    @Test
    fun `non-allowed number returns false`() {
        AllowSuffixStore.allow(prefs, "****5678")
        assertFalse(AllowSuffixStore.isAllowed(prefs, "09012349999"))
    }

    @Test
    fun `short number not allowed`() {
        assertFalse(AllowSuffixStore.isAllowed(prefs, "110"))
    }

    @Test
    fun `multiple allows work independently`() {
        AllowSuffixStore.allow(prefs, "****1111")
        AllowSuffixStore.allow(prefs, "****2222")
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09011111111"))
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09022222222"))
        assertFalse(AllowSuffixStore.isAllowed(prefs, "09033333333"))
    }

    @Test
    fun `overflow evicts oldest, keeps newest`() {
        // Fill to MAX with suffixes 0000..0099 (100 entries)
        for (i in 0 until 100) {
            AllowSuffixStore.allow(prefs, "****%04d".format(i))
        }
        // Adding a 101st entry should evict the oldest (0000), keep all others.
        AllowSuffixStore.allow(prefs, "****9999")
        assertFalse("oldest should be evicted", AllowSuffixStore.isAllowed(prefs, "09010000"))
        assertTrue("newest must survive", AllowSuffixStore.isAllowed(prefs, "09019999"))
        assertTrue("recent entry must survive", AllowSuffixStore.isAllowed(prefs, "09010099"))
    }

    @Test
    fun `duplicate allow is idempotent and does not grow list`() {
        AllowSuffixStore.allow(prefs, "****1234")
        AllowSuffixStore.allow(prefs, "****1234")
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09012341234"))
    }

    @Test
    fun `e164 number matches same suffix as domestic form`() {
        // After fix: isAllowed strips non-digits before taking last 4.
        // +819012345678 and 09012345678 both end in digits "5678".
        AllowSuffixStore.allow(prefs, "****5678")
        assertTrue(AllowSuffixStore.isAllowed(prefs, "+819012345678"))
    }

    @Test
    fun `allow with masked short number is a silent no-op`() {
        // BlockHistoryStore masks numbers ≤4 digits as "****" (no digit suffix).
        // allow("****") must not store anything — the suffix would be empty and
        // every 4-digit-or-shorter number would match, which is too broad.
        AllowSuffixStore.allow(prefs, "****")
        assertFalse(AllowSuffixStore.isAllowed(prefs, "0110"))
        assertFalse(AllowSuffixStore.isAllowed(prefs, "09012345678"))
    }

    @Test
    fun `revoke removes a previously allowed suffix`() {
        AllowSuffixStore.allow(prefs, "****5678")
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09012345678"))
        AllowSuffixStore.revoke(prefs, "****5678")
        assertFalse("suffix must be gone after revoke", AllowSuffixStore.isAllowed(prefs, "09012345678"))
    }

    @Test
    fun `revoke on absent suffix is a no-op`() {
        AllowSuffixStore.allow(prefs, "****1111")
        AllowSuffixStore.revoke(prefs, "****9999")  // not in list
        assertTrue("unrelated suffix must survive revoke", AllowSuffixStore.isAllowed(prefs, "09011111111"))
    }

    @Test
    fun `revoke with masked-only suffix is a no-op`() {
        AllowSuffixStore.allow(prefs, "****5678")
        AllowSuffixStore.revoke(prefs, "****")  // too short — no digits to extract
        assertTrue("suffix must survive invalid revoke", AllowSuffixStore.isAllowed(prefs, "09012345678"))
    }

    @Test
    fun `allow after revoke re-adds suffix`() {
        AllowSuffixStore.allow(prefs, "****5678")
        AllowSuffixStore.revoke(prefs, "****5678")
        AllowSuffixStore.allow(prefs, "****5678")
        assertTrue("re-added suffix must work", AllowSuffixStore.isAllowed(prefs, "09012345678"))
    }

    @Test
    fun `allow with trailing non-digit in masked number still extracts 4 digits`() {
        // "****1234X": takeLast(4) = "234X", filter{isDigit()} = "234" (only 3 digits) → old code
        // silently discarded this entry. New code: filter first → "1234", takeLast(4) → "1234" ✓
        AllowSuffixStore.allow(prefs, "****1234X")
        assertTrue("4 digit suffix extracted despite trailing non-digit",
            AllowSuffixStore.isAllowed(prefs, "09012341234"))
    }

    @Test
    fun `revoke with trailing non-digit removes the correct suffix`() {
        AllowSuffixStore.allow(prefs, "****1234")
        AllowSuffixStore.revoke(prefs, "****1234X")  // trailing non-digit, same 4 leading digits
        assertFalse("suffix must be removed even with trailing non-digit in masked arg",
            AllowSuffixStore.isAllowed(prefs, "09012341234"))
    }

    @Test
    fun `listAllowed returns empty list initially`() {
        assertTrue(AllowSuffixStore.listAllowed(prefs).isEmpty())
    }

    @Test
    fun `listAllowed returns newest first`() {
        AllowSuffixStore.allow(prefs, "****1111")
        AllowSuffixStore.allow(prefs, "****2222")
        AllowSuffixStore.allow(prefs, "****3333")
        assertEquals(listOf("3333", "2222", "1111"), AllowSuffixStore.listAllowed(prefs))
    }

    @Test
    fun `listAllowed reflects revoke`() {
        AllowSuffixStore.allow(prefs, "****1111")
        AllowSuffixStore.allow(prefs, "****2222")
        AllowSuffixStore.revoke(prefs, "****1111")
        assertEquals(listOf("2222"), AllowSuffixStore.listAllowed(prefs))
    }

    @Test
    fun `load re-applies MAX to oversized raw prefs keeping newest`() {
        // Legacy/corrupted prefs holding 101 valid suffixes (MAX is 100):
        // load must re-apply the bound the same way allow() does — newest
        // kept, oldest evicted — instead of returning all 101.
        val suffixes = (0..100).map { "%04d".format(it) }
        prefs.edit().putString("allow_suffix", suffixes.joinToString(" ")).apply()
        assertEquals(100, AllowSuffixStore.listAllowed(prefs).size)
        assertFalse("oldest must be evicted on load", AllowSuffixStore.isAllowed(prefs, "09010000"))
        assertTrue("newest must survive load", AllowSuffixStore.isAllowed(prefs, "09010100"))
    }

    @Test
    fun `load at exactly MAX keeps every entry`() {
        val suffixes = (0 until 100).map { "%04d".format(it) }
        prefs.edit().putString("allow_suffix", suffixes.joinToString(" ")).apply()
        assertEquals(100, AllowSuffixStore.listAllowed(prefs).size)
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09010000"))
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09010099"))
    }

    @Test
    fun `revoke round trip persists the load-capped list`() {
        // load() itself does not write back, but every mutation round-trips
        // through it: revoking one entry from oversized raw prefs must
        // persist the capped list (99), not the original 101.
        val suffixes = (0..100).map { "%04d".format(it) }
        prefs.edit().putString("allow_suffix", suffixes.joinToString(" ")).apply()
        AllowSuffixStore.revoke(prefs, "****0100")
        val raw = prefs.getString("allow_suffix", "") ?: ""
        assertEquals(99, raw.split(' ').filter { it.isNotBlank() }.size)
        assertFalse(AllowSuffixStore.isAllowed(prefs, "09010000"))
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09010099"))
    }

    @Test
    fun `load deduplicates raw prefs for display`() {
        // Corrupted/legacy raw prefs with a repeated token: listAllowed must
        // not surface the same suffix twice.
        prefs.edit().putString("allow_suffix", "1234 5678 1234").apply()
        assertEquals(listOf("5678", "1234"), AllowSuffixStore.listAllowed(prefs))
    }

    @Test
    fun `revoke of duplicated suffix fully removes it`() {
        // revoke() removes only the first matching element; without dedup on
        // load, a duplicated raw entry would survive revocation.
        prefs.edit().putString("allow_suffix", "1234 5678 1234").apply()
        AllowSuffixStore.revoke(prefs, "****1234")
        assertFalse("duplicated suffix must be gone after revoke",
            AllowSuffixStore.isAllowed(prefs, "09012341234"))
        assertTrue("unrelated suffix must survive",
            AllowSuffixStore.isAllowed(prefs, "09012345678"))
    }

    @Test
    fun `load counts cap after dedup so duplicates cannot evict real entries`() {
        // 101 raw tokens but only 100 distinct valid suffixes: all 100 must
        // survive — the duplicate must not occupy a cap slot.
        val tokens = (0 until 100).map { "%04d".format(it) } + "0099"
        prefs.edit().putString("allow_suffix", tokens.joinToString(" ")).apply()
        assertEquals(100, AllowSuffixStore.listAllowed(prefs).size)
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09010000"))
        assertTrue(AllowSuffixStore.isAllowed(prefs, "09010099"))
    }
}
