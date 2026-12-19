package com.orange.apple

import android.content.SharedPreferences
import androidx.core.content.edit
import java.security.MessageDigest

/**
 * Bounded, hashed spam cache with FIFO eviction.
 * (FIFO, not LRU: a re-blocked number's position in the eviction order is NOT
 * refreshed — add() returns early when the hash is already present. At
 * MAX_ENTRIES = 10,000 the distinction is inconsequential for real call
 * volumes, but the label should match what the code does.)
 *
 * PRIVACY DESIGN (arXiv:2304.02810, on-device blocklisting):
 * Numbers the user has blocked are sensitive — a blocklist reveals who the
 * user refuses to talk to. Storing them in plaintext means malware with
 * SharedPreferences access, or a forensic image of the device, can read the
 * user's block history. We instead store SHA-256 hashes: membership queries
 * still work (hash the incoming number, check set membership), but the
 * plaintext numbers never touch disk. This satisfies CLAUDE.md I5 (PII
 * minimisation — hash when storage is necessary).
 *
 * A phone number is low-entropy (≈10^10 JP numbers), so a determined attacker
 * with the on-disk hash set could brute-force it. This is NOT defense against
 * a global adversary; it is defense-in-depth that removes a trivially-readable
 * plaintext PII store. For Orange's threat model (casual malware, lost device,
 * backup leakage) it is a meaningful improvement at near-zero cost.
 *
 * The cache is bounded at MAX_ENTRIES with FIFO eviction; everything that can
 * grow is bounded (Carmack rule).
 */
internal object SpamCache {

    const val MAX_ENTRIES = 10_000

    /**
     * The membership index. Yes, every hash in here is ALSO in [KEY_ORDER], and
     * no, do not "deduplicate" them — this is a transposed index, not a stale
     * copy. SharedPreferences offers no way to persist a LinkedHashSet while
     * keeping O(1) lookup, so we buy time with space.
     *
     * Measured at MAX_ENTRIES = 10,000 (worst case: last element, 1000 reps):
     *   - membership via this Set ............. 240 ns
     *   - split(' ') + linear scan of KEY_ORDER  1,404,577 ns  (~5,852x slower)
     *   - substring search over KEY_ORDER ..... 5,077,974 ns  (~21,158x slower)
     *
     * Dropping this key halves the file (1,269 KB -> 634 KB) and costs 1.4 ms
     * per contains() — on the CallScreeningService hot path, called once per
     * phoneVariants() entry, under a hard 5-second deadline. Not a trade worth
     * making. (The substring variant is worse still and would also match on
     * partial hashes, which is a correctness bug.) See FEATURE_AUDIT §1-10.
     */
    private const val KEY_SET = SilentBlockerService.KEY_SPAM
    private const val KEY_ORDER = "spam_order"  // space-separated insertion order of hashes

    /**
     * Per-install salt. Delegated to SaltVault, which encrypts it with an
     * Android Keystore key (non-exportable, hardware-backed where available)
     * so a forensic image of /data cannot recover it. See ADR 006 / KeyDroid
     * (arXiv:2507.07927). Falls back to plaintext on non-Android test hosts.
     *
     * Cached in memory after first load: the salt is generated once at install
     * and never changes, so a Keystore round-trip (10–50 ms) on every incoming
     * call — which is in Android's latency-sensitive screening callback — is
     * unnecessary.
     *
     * Cache is keyed by the plaintext prefs sentinel so that JVM unit tests
     * using separate FakePrefs instances each get their own salt (each FakePrefs
     * has a distinct KEY_PLAIN_SALT value after its first SaltVault.salt() call).
     * On a real device there is only one SharedPreferences instance per app,
     * so the cache key never changes after first initialization.
     */
    @Volatile private var cachedSalt: String? = null
    @Volatile private var cachedSaltKey: String? = null  // prefs sentinel used to populate cache

    @Synchronized
    private fun salt(prefs: SharedPreferences): String {
        // Read the prefs sentinel that identifies which install this salt belongs to.
        // SaltVault stores plaintext fallback under "spam_salt"; encrypted form under "spam_salt_enc".
        val prefsKey = prefs.getString("spam_salt", null) ?: prefs.getString("spam_salt_enc", null)
        if (cachedSalt != null && prefsKey != null && prefsKey == cachedSaltKey) return cachedSalt!!
        return SaltVault.salt(prefs).also { s ->
            cachedSalt = s
            cachedSaltKey = prefs.getString("spam_salt", null) ?: prefs.getString("spam_salt_enc", null)
        }
    }

    /** Salted SHA-256 hex of a normalized phone number. */
    internal fun hash(prefs: SharedPreferences, number: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest((salt(prefs) + number).toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /** Set of stored salted hashes. */
    @Synchronized
    fun snapshot(prefs: SharedPreferences): Set<String> =
        prefs.getStringSet(KEY_SET, emptySet()) ?: emptySet()

    /**
     * True if [number] is in the cache (salted-hashes internally).
     *
     * Prunes expired entries first, so an expired judgement never produces a
     * hit and the file does not accumulate dead entries. Pruning is a no-op
     * (read-only) unless something actually expired.
     */
    @Synchronized
    @JvmOverloads
    fun contains(
        prefs: SharedPreferences,
        number: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (number.isEmpty()) return false
        pruneExpired(prefs, nowMs)
        pruneOverflow(prefs, nowMs)
        return hash(prefs, number) in snapshot(prefs)
    }

    /**
     * Default lifetime for an entry added with [expiring] = true.
     *
     * 180 days. Chosen to sit above the realistic number-reassignment window
     * without being so long that a stale judgement outlives its usefulness:
     * JP carriers have been reported reusing cancelled numbers in as little as a
     * few months, and 総務省 targets ~3 years for genuinely unused ranges. Six
     * months keeps the fast path effective for a scammer who keeps working a
     * number, while guaranteeing that a number they abandoned stops being
     * silenced for its next owner. See docs/FEATURE_AUDIT.md §1-8.
     */
    const val DEFAULT_TTL_MS = 180L * 24 * 60 * 60 * 1000

    /**
     * Add a number (stored as its hash). Returns true if newly added.
     * FIFO eviction once MAX_ENTRIES is exceeded.
     *
     * @param expiring when true the entry is written with an expiry stamp of
     *   [nowMs] + [ttlMs] and stops matching after that; when false (the
     *   default) it is permanent, exactly as before. Callers decide via
     *   [isExpiringSilence]; entries created from explicit user intent stay
     *   permanent.
     */
    @Synchronized
    @JvmOverloads
    fun add(
        prefs: SharedPreferences,
        number: String,
        expiring: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = DEFAULT_TTL_MS,
    ): Boolean {
        if (number.isEmpty()) return false
        val h = hash(prefs, number)
        // The order list is the eviction record and the set is its index;
        // the two are written together by every mutation, so the set is
        // derived from the (capped, cross-referenced) order rather than
        // patched incrementally. A hash that is in the set but not in the
        // order — partial-write corruption — could otherwise never be
        // evicted and would hold the cache above MAX_ENTRIES forever.
        val order = orderList(prefs, nowMs)
        if (order.any { hashOf(it) == h }) return false

        order.addLast(if (expiring) "$h$EXPIRY_SEP${nowMs + ttlMs}" else h)

        while (order.size > MAX_ENTRIES) {
            order.removeFirst()
        }

        val current = order.mapTo(mutableSetOf()) { hashOf(it) }
        prefs.edit {
            putStringSet(KEY_SET, current)
            putString(KEY_ORDER, order.joinToString(" "))
        }
        return true
    }

    /** Remove a number (used by RestoreReceiver). Returns true if present. */
    @Synchronized
    @JvmOverloads
    fun remove(
        prefs: SharedPreferences,
        number: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (number.isEmpty()) return false
        val h = hash(prefs, number)
        // Presence is judged on the raw set, as before: an orphaned hash
        // (in the set but outside the eviction order) still counts as
        // present, and removing it must purge it.
        if (h !in snapshot(prefs)) return false
        val order = orderList(prefs, nowMs)
        // Match on the hash portion: the token may carry an expiry suffix.
        order.removeAll { hashOf(it) == h }
        // Like add(), the set written back is derived from the order, not
        // patched incrementally. Patching the raw set preserved every other
        // hash the order no longer carries — orphans from partial writes,
        // expired entries, over-cap excess — leaving the two keys in
        // disagreement (and the set above MAX_ENTRIES) until some later
        // read happened to repair them.
        val current = order.mapTo(mutableSetOf()) { hashOf(it) }
        prefs.edit {
            putStringSet(KEY_SET, current)
            putString(KEY_ORDER, order.joinToString(" "))
        }
        return true
    }

    /**
     * Entries are stored in KEY_ORDER as either `hash` (permanent, the original
     * format) or `hash|expiryEpochMs`. Reading tolerates both, so an install
     * that predates expiry support keeps working and its existing entries stay
     * permanent — no migration step, no data loss.
     */
    private const val EXPIRY_SEP = '|'

    /** Hash portion of a KEY_ORDER token, with or without an expiry suffix. */
    private fun hashOf(token: String): String = token.substringBefore(EXPIRY_SEP)

    /**
     * True if [token] must be dropped as expired or malformed at [nowMs].
     * A backward clock (nowMs < stamp) simply means "not yet expired", which is
     * the safe direction: we keep silencing rather than suddenly un-blocking a
     * scammer because the clock moved.
     *
     * The writer emits either a bare hash (permanent) or hash|digits (expiring).
     * A non-numeric suffix is neither, and treating it like a bare hash silently
     * upgrades one temporary automatic block into a permanent one. Drop it with
     * the expired entries instead.
     */
    private fun isExpired(token: String, nowMs: Long): Boolean {
        val sep = token.indexOf(EXPIRY_SEP)
        if (sep < 0) return false                       // permanent entry
        val stamp = token.substring(sep + 1).toLongOrNull() ?: return true
        return nowMs >= stamp
    }

    private fun orderList(prefs: SharedPreferences, nowMs: Long): ArrayDeque<String> {
        val raw = prefs.getString(KEY_ORDER, "") ?: ""
        if (raw.isEmpty()) return ArrayDeque()
        // Cross-reference with KEY_SET to drop any stale hashes that survived a partial
        // write (e.g., process kill between putStringSet and putString on an older OS).
        // Re-apply MAX_ENTRIES here too: the stored order is insertion order
        // (oldest first), so takeLast() keeps the newest entries — the same
        // FIFO eviction add() applies on the write path.
        val known = prefs.getStringSet(KEY_SET, emptySet()).orEmpty()
        return ArrayDeque(
            raw.split(' ').filter {
                it.isNotBlank() && hashOf(it) in known && !isExpired(it, nowMs)
            }.takeLast(MAX_ENTRIES)
        )
    }

    /**
     * Drop expired entries from both KEY_SET and KEY_ORDER. Called from
     * [contains] on the screening hot path, which is also the only place that
     * reliably runs often enough to keep the file from carrying dead weight.
     * Writes only when something expired or the two keys are inconsistent,
     * so the common case is a read-only pass.
     */
    @Synchronized
    private fun pruneExpired(prefs: SharedPreferences, nowMs: Long) {
        val raw = prefs.getString(KEY_ORDER, "") ?: ""
        if (raw.isEmpty() || EXPIRY_SEP !in raw) return  // nothing can expire
        val tokens = raw.split(' ').filter { it.isNotBlank() }
        val known = prefs.getStringSet(KEY_SET, emptySet()).orEmpty()
        val live = tokens
            .filterNot { isExpired(it, nowMs) }
            .filter { hashOf(it) in known }
        if (live.size == tokens.size) return             // nothing expired or inconsistent
        val liveHashes = live.map { hashOf(it) }.toMutableSet()
        prefs.edit {
            putStringSet(KEY_SET, liveHashes)
            putString(KEY_ORDER, live.joinToString(" "))
        }
    }

    /**
     * Re-apply the MAX_ENTRIES bound on the read path, mirroring
     * [pruneExpired]: the write path caps the cache, but legacy or
     * corrupted prefs can hold more than the cap, and contains() would
     * keep matching the excess until some write happened to evict it.
     * Worse, a hash present in KEY_SET but missing from KEY_ORDER
     * (partial-write corruption) is outside the eviction record, so no
     * write would ever remove it and the set stayed above the cap
     * permanently. When the stored state is oversized or the two keys
     * disagree in membership or count, rewrite both from the capped order list.
     * Read-only in the common (consistent, within-cap) case.
     */
    @Synchronized
    private fun pruneOverflow(prefs: SharedPreferences, nowMs: Long) {
        val raw = prefs.getString(KEY_ORDER, "") ?: ""
        val current = prefs.getStringSet(KEY_SET, emptySet()).orEmpty()
        val tokens = if (raw.isEmpty()) emptyList() else raw.split(' ').filter { it.isNotBlank() }
        val tokenCount = tokens.size
        val tokenHashes = tokens.mapTo(mutableSetOf()) { hashOf(it) }
        if (current.size <= MAX_ENTRIES && tokenCount <= MAX_ENTRIES &&
            current.size == tokenCount && current == tokenHashes
        ) {
            return // consistent and within the bound: nothing to repair
        }
        val order = orderList(prefs, nowMs)
        val liveHashes = order.mapTo(mutableSetOf()) { hashOf(it) }
        if (current == liveHashes && tokenCount == order.size) return
        prefs.edit {
            putStringSet(KEY_SET, liveHashes)
            putString(KEY_ORDER, order.joinToString(" "))
        }
    }
}
