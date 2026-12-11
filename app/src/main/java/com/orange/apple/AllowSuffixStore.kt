package com.orange.apple

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Stores "allow by suffix" entries created when the user taps Allow in
 * HistoryActivity. Because history entries store only masked numbers
 * (last 4 digits), we can't do exact SpamCache removal. Instead we store
 * the 4-digit suffix here, and SilentBlockerService checks this before
 * consulting SpamCache.
 *
 * Trade-off accepted: a 4-digit suffix allow is less precise than an
 * exact number. In practice, the user taps Allow because a specific caller
 * was wrongly blocked; the suffix match is a best-effort unblock that covers
 * the common case without storing the full number.
 *
 * Max 100 entries, ordered by insertion time (newest last). When the list
 * overflows, the OLDEST entry is evicted. Stored as a space-separated string
 * rather than a StringSet — StringSet has no defined iteration order, so
 * toList().takeLast(MAX) on a HashSet-backed set would discard entries
 * arbitrarily (including the newly-added one the user just requested).
 */
internal object AllowSuffixStore {

    private const val KEY = "allow_suffix"
    private const val MAX = 100
    private const val SUFFIX_DIGITS = 4  // must match BlockHistoryStore's mask length

    @Synchronized
    fun allow(prefs: SharedPreferences, maskedNumber: String) {
        val suffix = maskedNumber.filter { it.isDigit() }.takeLast(SUFFIX_DIGITS)
        if (suffix.length < SUFFIX_DIGITS) return
        val ordered = loadOrdered(prefs).toMutableList()
        if (suffix !in ordered) {
            ordered.add(suffix)
            if (ordered.size > MAX) ordered.removeAt(0)   // evict oldest
        }
        save(prefs, ordered)
    }

    /**
     * Remove a previously-allowed suffix. Called from SettingsActivity's
     * "Allowed numbers" list when the user taps Remove on an entry.
     * No-op if the suffix is not in the list.
     */
    @Synchronized
    fun revoke(prefs: SharedPreferences, maskedNumber: String) {
        val suffix = maskedNumber.filter { it.isDigit() }.takeLast(SUFFIX_DIGITS)
        if (suffix.length < SUFFIX_DIGITS) return
        val ordered = loadOrdered(prefs).toMutableList()
        if (ordered.remove(suffix)) save(prefs, ordered)
    }

    /**
     * Returns all currently-allowed suffixes, newest first, for display in
     * a management UI (e.g. Settings "Allowed numbers" list) so a user can
     * see and revoke a suffix-allow they no longer want.
     */
    @Synchronized
    fun listAllowed(prefs: SharedPreferences): List<String> = loadOrdered(prefs).asReversed()

    @Synchronized
    fun isAllowed(prefs: SharedPreferences, number: String): Boolean {
        if (number.length < SUFFIX_DIGITS) return false
        val suffix = number.filter { it.isDigit() }.takeLast(SUFFIX_DIGITS)
        if (suffix.length < SUFFIX_DIGITS) return false
        return suffix in loadOrdered(prefs)
    }

    private fun loadOrdered(prefs: SharedPreferences): List<String> {
        val raw = prefs.getString(KEY, "") ?: ""
        return if (raw.isBlank()) emptyList()
        // Re-apply the bound on read, not just on write: legacy or corrupted
        // prefs can hold more valid suffixes than allow() would ever save.
        // Stored order is insertion order (newest last), so takeLast() keeps
        // the newest entries and evicts the oldest — the same eviction
        // allow() applies. loadOrdered does not write back, but every
        // mutation (allow/revoke) round-trips through it, so the capped
        // view is what the next save persists.
        // Drop duplicates before counting the cap: corrupted prefs with
        // repeated tokens must not occupy MAX slots, and revoke() removes
        // only the first matching element, so a duplicated suffix would
        // survive revocation. distinct() keeps first occurrences — the
        // same convention PrefixBlockStore.loadOrdered uses.
        else raw.split(' ').filter { it.length == SUFFIX_DIGITS && it.all { c -> c.isDigit() } }
            .distinct()
            .takeLast(MAX)
    }

    private fun save(prefs: SharedPreferences, ordered: List<String>) {
        prefs.edit { putString(KEY, ordered.joinToString(" ")) }
    }
}
