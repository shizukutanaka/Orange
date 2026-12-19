package com.orange.apple

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the notification rate limiter. Uses an in-memory fake
 * SharedPreferences to avoid Android/Robolectric for what is, at its core,
 * a pure counter-and-window test.
 */
class NotificationRateLimiterTest {

    @Test fun first_notification_fires() {
        val p = FakePrefs()
        assertTrue(NotificationRateLimiter.shouldNotify(p, "+111", 1000L))
    }

    @Test fun same_number_within_window_does_not_fire_again() {
        val p = FakePrefs()
        NotificationRateLimiter.shouldNotify(p, "+111", 1000L)
        assertFalse(NotificationRateLimiter.shouldNotify(p, "+111", 2000L))
    }

    @Test fun five_distinct_numbers_all_fire() {
        val p = FakePrefs()
        repeat(5) { i ->
            assertTrue(NotificationRateLimiter.shouldNotify(p, "+$i", 1000L + i))
        }
    }

    @Test fun sixth_distinct_number_in_window_is_silenced() {
        val p = FakePrefs()
        repeat(5) { i ->
            NotificationRateLimiter.shouldNotify(p, "+$i", 1000L + i)
        }
        assertFalse(NotificationRateLimiter.shouldNotify(p, "+5", 1100L))
    }

    @Test fun window_rolls_over_allowing_new_notifications() {
        val p = FakePrefs()
        repeat(5) { i ->
            NotificationRateLimiter.shouldNotify(p, "+$i", 1000L + i)
        }
        val afterWindow = 1000L + NotificationRateLimiter.WINDOW_MS + 1
        assertTrue(NotificationRateLimiter.shouldNotify(p, "+9", afterWindow))
    }

    @Test fun withheld_number_empty_string_deduped_within_window() {
        // Withheld calls arrive with number = "". The space-separated serialization
        // drops empty strings via filter { isNotBlank() }, so without a sentinel
        // the per-number dedup fails and 5 withheld notifications fire per window.
        val p = FakePrefs()
        assertTrue(NotificationRateLimiter.shouldNotify(p, "", 1000L))
        // Second withheld call in the same window must be suppressed.
        assertFalse(NotificationRateLimiter.shouldNotify(p, "", 2000L))
        assertFalse(NotificationRateLimiter.shouldNotify(p, "", 3000L))
    }

    @Test fun negative_stored_count_does_not_defeat_cap() {
        // Corrupted/legacy stored count below zero must not let more than
        // MAX_NOTIFS_PER_WINDOW notifications fire in one window.
        val base = 1_700_000_000_000L
        val p = FakePrefs()
        p.edit().putLong("nrl_window_start", base).putInt("nrl_window_count", -3).putString("nrl_seen_numbers", "").apply()
        var fired = 0
        repeat(10) { i -> if (NotificationRateLimiter.shouldNotify(p, "+probe$i", base + i)) fired++ }
        assertEquals(NotificationRateLimiter.MAX_NOTIFS_PER_WINDOW, fired)
    }

    @Test fun oversized_stored_seen_does_not_expand_storage() {
        // Stored seen set larger than the cap: a new number must not fire
        // (cap already exhausted) and storage must not grow further.
        val base = 1_700_000_000_000L
        val p = FakePrefs()
        val bigSeen = (1..100).joinToString(" ") { "h$it" }
        p.edit().putLong("nrl_window_start", base).putInt("nrl_window_count", 0).putString("nrl_seen_numbers", bigSeen).apply()
        assertFalse(NotificationRateLimiter.shouldNotify(p, "+probe-new", base + 1))
        val stored = p.getString("nrl_seen_numbers", "") ?: ""
        assertTrue(stored.split(' ').filter { it.isNotBlank() }.size <= NotificationRateLimiter.MAX_NOTIFS_PER_WINDOW)
    }

    @Test fun overflowing_stored_window_start_resets_window() {
        val now = 1_700_000_000_000L
        val p = FakePrefs()
        p.edit()
            .putLong("nrl_window_start", Long.MIN_VALUE)
            .putInt("nrl_window_count", NotificationRateLimiter.MAX_NOTIFS_PER_WINDOW)
            .putString("nrl_seen_numbers", "h1 h2 h3 h4 h5")
            .apply()

        assertTrue(NotificationRateLimiter.shouldNotify(p, "+probe", now))
        assertEquals(now, p.getLong("nrl_window_start", 0L))
    }

    @Test fun backward_clock_jump_resets_window() {
        // If the system clock jumps backward, the window must reset to avoid
        // a permanent state where the rate limiter is disabled.
        // NOTE: use REALISTIC epoch-ms timestamps. KEY_WINDOW_START defaults to 0L,
        // and windowStart is only anchored to nowMs on the first call where
        // `nowMs - 0 >= WINDOW_MS`. With tiny timestamps (e.g. 1000) that never
        // holds, so windowStart stays 0 and the `nowMs < windowStart` backward-jump
        // guard can never fire — an artifact of unrealistic values, not the code.
        val base = 1_700_000_000_000L
        val p = FakePrefs()
        // Fill window at base..base+4 (windowStart anchors to base on the first call).
        repeat(5) { i ->
            NotificationRateLimiter.shouldNotify(p, "+$i", base + i)
        }
        // Next distinct number in same window is silenced.
        assertFalse(NotificationRateLimiter.shouldNotify(p, "+99", base + 100))
        // System clock jumps backward before windowStart → window resets, allowing again.
        assertTrue(NotificationRateLimiter.shouldNotify(p, "+99", base - 500))
        // Subsequent notifications in the new window fire until the limit is reached.
        assertTrue(NotificationRateLimiter.shouldNotify(p, "+98", base - 499))
    }
}

/**
 * Minimal in-memory SharedPreferences for unit testing.
 * Only implements the methods the code under test actually calls.
 */
internal class FakePrefs : SharedPreferences {

    // Synchronized so concurrent-access tests (e.g. SpamCacheTest.concurrent_add)
    // exercise the class under test rather than undefined HashMap behaviour.
    private val store = java.util.Collections.synchronizedMap(mutableMapOf<String, Any?>())

    override fun getAll(): MutableMap<String, *> = synchronized(store) { store.toMutableMap() }
    override fun getString(k: String?, d: String?): String? = store[k] as? String ?: d
    override fun getStringSet(k: String?, d: MutableSet<String>?) =
        (store[k] as? Set<String>)?.toMutableSet() ?: d
    override fun getInt(k: String?, d: Int): Int = (store[k] as? Int) ?: d
    override fun getLong(k: String?, d: Long): Long = (store[k] as? Long) ?: d
    override fun getFloat(k: String?, d: Float): Float = (store[k] as? Float) ?: d
    override fun getBoolean(k: String?, d: Boolean): Boolean = (store[k] as? Boolean) ?: d
    override fun contains(k: String?): Boolean = store.containsKey(k)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    override fun edit(): SharedPreferences.Editor = FakeEditor()

    inner class FakeEditor : SharedPreferences.Editor {
        private val pending = mutableMapOf<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clearAll = false

        override fun putString(k: String, v: String?) = apply { pending[k] = v }
        override fun putStringSet(k: String, v: MutableSet<String>?) = apply { pending[k] = v }
        override fun putInt(k: String, v: Int) = apply { pending[k] = v }
        override fun putLong(k: String, v: Long) = apply { pending[k] = v }
        override fun putFloat(k: String, v: Float) = apply { pending[k] = v }
        override fun putBoolean(k: String, v: Boolean) = apply { pending[k] = v }
        override fun remove(k: String) = apply { removals.add(k) }
        override fun clear() = apply { clearAll = true }
        override fun apply() { commit() }
        override fun commit(): Boolean {
            synchronized(store) {
                if (clearAll) store.clear()
                removals.forEach(store::remove)
                store.putAll(pending)
            }
            return true
        }
    }
}
