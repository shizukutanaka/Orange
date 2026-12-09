package com.orange.apple

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * The one write path for the outbound-known set (SilentBlockerService
 * .KEY_OUTBOUND): salted hashes of numbers the user has dialled or
 * restored, which Layer 4/5 consult before any silencing layer.
 *
 * The set is bounded at SilentBlockerService.MAX_OUTBOUND_ENTRIES.
 * That bound used to be applied by each writer separately — the two
 * dial paths (SilentBlockerService.handleOutgoing, CallStateObserver)
 * trimmed after adding, but RestoreReceiver added without trimming,
 * so restores alone could hold the set above the bound indefinitely
 * (measured: a full set plus one restore-style add left 1,001 entries),
 * contradicting the bound RestoreReceiver's own KDoc promises for the
 * set. All three writers now come through here, so the bound cannot
 * drift between them again.
 *
 * Eviction removes arbitrary excess entries (a StringSet has no
 * order), exactly as the previous per-writer trims did; at 1,000
 * entries which specific hash is dropped is inconsequential — the set
 * is a trust hint, not a record.
 */
internal object OutboundKnown {

    /** Record [number] as outbound-known. No-op for an empty number. */
    fun add(prefs: SharedPreferences, number: String) {
        if (number.isEmpty()) return
        addHash(prefs, SpamCache.hash(prefs, number))
    }

    /**
     * Record an already-computed salted [hash] as outbound-known
     * (RestoreReceiver has the hash in hand before it erases the
     * number's SpamCache entries). Writes only when the set changes.
     */
    fun addHash(prefs: SharedPreferences, hash: String) {
        val set = prefs.getStringSet(SilentBlockerService.KEY_OUTBOUND, emptySet())
            .orEmpty().toMutableSet()
        if (!set.add(hash)) return
        if (set.size > SilentBlockerService.MAX_OUTBOUND_ENTRIES) {
            val iter = set.iterator()
            repeat(set.size - SilentBlockerService.MAX_OUTBOUND_ENTRIES) {
                iter.next(); iter.remove()
            }
        }
        prefs.edit { putStringSet(SilentBlockerService.KEY_OUTBOUND, set) }
    }
}
