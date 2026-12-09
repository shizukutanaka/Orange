package com.orange.apple

import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Stores the user's prefix block rules (see PrefixRules.kt) in
 * SharedPreferences, in the same style as AllowSuffixStore: a single
 * ordered, space-separated string rather than a StringSet, so list
 * order in Settings is the order the user added the rules and eviction
 * is deterministic.
 *
 * Encoding: one token per rule, "n" + digits for national scope,
 * "e" + digits for e164 scope ("n0800", "e8190"). Digits and the two
 * scope letters are the only characters a canonical rule can contain,
 * so the encoding needs no escaping.
 *
 * Unlike AllowSuffixStore, add() does NOT silently evict at the cap:
 * an evicted suffix-allow costs a re-tap, but an evicted block rule
 * silently un-blocks a whole range the user believes is blocked.
 * At the cap, add() returns false and Settings says so.
 *
 * For the same reason, loadOrdered does not re-apply the cap to stored
 * prefs either. An over-cap stored value (legacy data, corruption, a
 * hand edit) keeps every rule in force and on display instead of the
 * tail being dropped silently; the cap is a gate at write time — add()
 * here and the entry cap in BlockListTransfer — and removals walk the
 * store back under it, persisted on the next save. The no-drop property
 * holds across the load -> save round trip too: a save after such a
 * load writes back every rule that survived parsing, in order, and a
 * refused add leaves the stored value byte-identical.
 */
internal object PrefixBlockStore {

    private const val KEY = "prefix_rules"
    const val MAX_ENTRIES = 200

    /** Adds [rule] unless already present. Returns false if the store is full. */
    @Synchronized
    fun add(prefs: SharedPreferences, rule: PrefixRule): Boolean {
        val ordered = loadOrdered(prefs).toMutableList()
        if (rule in ordered) return true
        if (ordered.size >= MAX_ENTRIES) return false
        ordered.add(rule)
        save(prefs, ordered)
        return true
    }

    /** Removes [rule]. No-op if absent. */
    @Synchronized
    fun remove(prefs: SharedPreferences, rule: PrefixRule) {
        val ordered = loadOrdered(prefs).toMutableList()
        if (ordered.remove(rule)) save(prefs, ordered)
    }

    /** All rules, newest first, for display in Settings. */
    @Synchronized
    fun list(prefs: SharedPreferences): List<PrefixRule> = loadOrdered(prefs).asReversed()

    /** All rules in insertion order — the order the engine consults them. */
    @Synchronized
    fun listForEngine(prefs: SharedPreferences): List<PrefixRule> = loadOrdered(prefs)

    private fun loadOrdered(prefs: SharedPreferences): List<PrefixRule> {
        val raw = prefs.getString(KEY, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(' ').mapNotNull { token ->
            if (token.length < 4) return@mapNotNull null
            val scope = when (token[0]) {
                'n' -> PrefixRule.SCOPE_NATIONAL
                'e' -> PrefixRule.SCOPE_E164
                else -> return@mapNotNull null
            }
            val digits = token.substring(1)
            if (digits.length !in 3..15 || digits.any { it !in '0'..'9' }) return@mapNotNull null
            if (scope == PrefixRule.SCOPE_NATIONAL && !digits.startsWith("0")) return@mapNotNull null
            if (scope == PrefixRule.SCOPE_E164 && digits.startsWith("0")) return@mapNotNull null
            PrefixRule(digits, scope)
        }.distinct()
    }

    private fun save(prefs: SharedPreferences, ordered: List<PrefixRule>) {
        val raw = ordered.joinToString(" ") { rule ->
            (if (rule.scope == PrefixRule.SCOPE_E164) "e" else "n") + rule.prefix
        }
        prefs.edit { putString(KEY, raw) }
    }
}
