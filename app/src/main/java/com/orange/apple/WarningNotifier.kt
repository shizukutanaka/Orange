package com.orange.apple

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.content.edit

/**
 * Centralized warning notification builder.
 *
 * Extracted from SilentBlockerService (which was 240 LOC and growing).
 * Carmack rule: the screening service should decide and dispatch;
 * the notification builder should format and display. Mixing them
 * couples Android UI details into a latency-sensitive callback.
 *
 * All notifications follow the same pattern:
 *   - High-priority heads-up
 *   - Optional "家族に連絡" action (if FamilyCallback is configured)
 *   - Auto-cancel
 *
 * Cross-channel coordination (FEATURE_AUDIT.md §2-1): showPoliceWarning,
 * showTaxAgencyWarning, and showHighRiskHourWarning each record that a
 * heads-up warning fired for the call's number (see wasWarnedRecently /
 * recordWarningShown below). PostCallAdvisor checks this to skip its own
 * separately-worded #9110 advisory when the same call already got one of
 * these warnings — narrowly scoped to that one redundant pair, not a
 * general suppression framework across all 8 notification channels.
 */
internal object WarningNotifier {

    private const val CHANNEL_POLICE = "orange_police_warn"
    private const val CHANNEL_TAX = "orange_tax_warn"
    private const val CHANNEL_HIGHRISK = "orange_highrisk"
    private const val CHANNEL_OUTBOUND = "orange_outbound_warn"

    /** Police HQ impersonation warning. Call RINGS but user sees heads-up.
     *  @param highSeverity true when STIR/SHAKEN also reports FAILED — escalated 🚨 alert. */
    @Synchronized
    fun showPoliceWarning(ctx: Context, number: String, hqName: String, highSeverity: Boolean = false) {
        val mgr = notifManager(ctx) ?: return
        val prefs = ctx.getSharedPreferences(SilentBlockerService.PREFS, Context.MODE_PRIVATE)
        recordWarningShown(prefs, number, System.currentTimeMillis())
        ensureChannel(ctx, mgr, CHANNEL_POLICE,
            ctx.getString(R.string.notif_channel_police_warn),
            NotificationManager.IMPORTANCE_HIGH)

        val title = if (highSeverity)
            ctx.getString(R.string.police_warn_title_high, hqName)
        else
            ctx.getString(R.string.police_warn_title, hqName)

        val builder = NotificationCompat.Builder(ctx, CHANNEL_POLICE)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(ctx.getString(R.string.police_warn_body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)

        addFamilyAction(ctx, builder)
        mgr.notify(TrustNotifier.notifIdFor(number) xor 0x0BADE, builder.build())
    }

    /** Tax-authority impersonation warning. Call RINGS but user sees heads-up.
     *  Mirrors showPoliceWarning — same rationale, distinct channel and copy.
     *  @param highSeverity true when STIR/SHAKEN also reports FAILED — escalated 🚨 alert. */
    @Synchronized
    fun showTaxAgencyWarning(ctx: Context, number: String, agencyName: String, highSeverity: Boolean = false) {
        val mgr = notifManager(ctx) ?: return
        val prefs = ctx.getSharedPreferences(SilentBlockerService.PREFS, Context.MODE_PRIVATE)
        recordWarningShown(prefs, number, System.currentTimeMillis())
        ensureChannel(ctx, mgr, CHANNEL_TAX,
            ctx.getString(R.string.notif_channel_tax_warn),
            NotificationManager.IMPORTANCE_HIGH)

        val title = if (highSeverity)
            ctx.getString(R.string.tax_warn_title_high, agencyName)
        else
            ctx.getString(R.string.tax_warn_title, agencyName)

        val builder = NotificationCompat.Builder(ctx, CHANNEL_TAX)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(ctx.getString(R.string.tax_warn_body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)

        addFamilyAction(ctx, builder)
        mgr.notify(TrustNotifier.notifIdFor(number) xor 0x07A400, builder.build())
    }

    /**
     * Soft warning for unknown domestic mobile during アポ電 peak hours.
     *
     * @param callingCode Home country's ITU calling code (e.g. "81" for JP), used to
     *   canonicalise the rate-limit key to the domestic trunk form (0XXXXXXXXXX).
     *   Without this, a carrier that sometimes delivers "+819012345678" and sometimes
     *   "09012345678" for the same number would create two rate-limit buckets,
     *   allowing two warning notifications per 24 hours for the same caller.
     */
    @Synchronized
    fun showHighRiskHourWarning(ctx: Context, number: String, callingCode: String? = null) {
        // Rate-limit: once per 24 h per number — same philosophy as PostCallAdvisor.
        // Key uses the domestic trunk form so domestic ↔ E.164 variants share one bucket.
        val keyNumber = if (callingCode != null)
            phoneVariants(number, callingCode).firstOrNull { !it.startsWith("+") } ?: number
        else number
        val prefs = ctx.getSharedPreferences(SilentBlockerService.PREFS, Context.MODE_PRIVATE)
        pruneStaleRateLimitKeys(prefs, System.currentTimeMillis())
        // Hash the number so SharedPreferences key names don't expose caller identity
        // to device backup or forensic inspection. Mirrors SpamCache's PII-minimisation
        // approach (CLAUDE.md I5). take(16) = 64 bits — sufficient for a dedup key.
        val key = "highrisk_last_${SpamCache.hash(prefs, keyNumber).take(16)}"
        val now = System.currentTimeMillis()
        val last = prefs.getLong(key, 0L)
        if (last > 0L && (now < last || now - last < HIGHRISK_WARN_WINDOW_MS)) return
        prefs.edit { putLong(key, now) }  // putLong overwrites in place — no need to remove first
        recordWarningShown(prefs, number, now)

        val mgr = notifManager(ctx) ?: return
        ensureChannel(ctx, mgr, CHANNEL_HIGHRISK,
            ctx.getString(R.string.notif_channel_highrisk),
            NotificationManager.IMPORTANCE_DEFAULT)

        val builder = NotificationCompat.Builder(ctx, CHANNEL_HIGHRISK)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(ctx.getString(R.string.highrisk_warn_title))
            .setContentText(ctx.getString(R.string.highrisk_warn_body))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)

        addFamilyAction(ctx, builder)
        mgr.notify(TrustNotifier.notifIdFor(number) xor 0x0A70E, builder.build())
    }

    /**
     * Warning when user dials a recently-blocked number.
     *
     * Deduplicated per-number with a 1-hour window: the OutboundGuard window is
     * 24 hours, meaning repeated dials to the same number within a day would
     * generate a new heads-up notification each time. One warning per hour is
     * enough — the user has already been told.
     *
     * @param urgent true when the number was flagged within OutboundGuard.ACTIVE_SCAM_WINDOW_MS
     *   (15 min) of this dial — the user is very likely calling back mid-scam rather than
     *   redialing a number from earlier in the day. Shows a stronger 🚨 warning instead of
     *   the routine one. Never blocks the call either way — outbound calls are always the
     *   user's choice; this only changes how loudly Orange asks them to reconsider.
     */
    @Synchronized
    fun showOutboundWarning(ctx: Context, number: String, urgent: Boolean = false) {
        val prefs = ctx.getSharedPreferences(SilentBlockerService.PREFS, Context.MODE_PRIVATE)
        pruneStaleRateLimitKeys(prefs, System.currentTimeMillis())
        // Hash so the SharedPreferences key name doesn't expose the dialled number to
        // backup readers. take(16) = 64-bit dedup key, collision risk negligible at ≤64
        // entries (same Carmack bound as WangiriTracker/OutboundGuard).
        val rateKey = "outbound_warn_ts_${SpamCache.hash(prefs, number).take(16)}"
        val now = System.currentTimeMillis()
        val last = prefs.getLong(rateKey, 0L)
        if (last > 0L && (now < last || now - last < OUTBOUND_WARN_WINDOW_MS)) return
        prefs.edit { putLong(rateKey, now) }

        val mgr = notifManager(ctx) ?: return
        ensureChannel(ctx, mgr, CHANNEL_OUTBOUND,
            ctx.getString(R.string.notif_channel_outbound_warn),
            NotificationManager.IMPORTANCE_HIGH)

        val title = if (urgent)
            ctx.getString(R.string.outbound_warn_title_urgent)
        else
            ctx.getString(R.string.outbound_warn_title)
        val body = if (urgent)
            ctx.getString(R.string.outbound_warn_body_urgent)
        else
            ctx.getString(R.string.outbound_warn_body)

        val builder = NotificationCompat.Builder(ctx, CHANNEL_OUTBOUND)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)

        addFamilyAction(ctx, builder)
        mgr.notify(TrustNotifier.notifIdFor(number) xor 0x0CAFE, builder.build())
    }

    private const val OUTBOUND_WARN_WINDOW_MS = 60L * 60 * 1000  // 1 hour dedup window
    private const val HIGHRISK_WARN_WINDOW_MS = 24L * 60 * 60 * 1000  // 24 hour dedup window

    /**
     * Cross-channel dedup window (FEATURE_AUDIT.md §2-1): PostCallAdvisor checks
     * this to skip its own notification if a police/tax/high-risk-hour heads-up
     * warning already fired for the same call. 10 minutes generously covers
     * ring + talk + the brief gap until CallStateObserver.onIdle() runs — long
     * enough to catch the SAME call, short enough that a genuinely new call
     * from the same number hours later still gets its own advisory.
     *
     * Deliberately narrow in scope: this coordinates only the one redundant
     * pair identified in the audit (a heads-up warning immediately followed by
     * PostCallAdvisor's separately-worded #9110 advisory for the same call),
     * not a general N-channel suppression framework — each channel keeps its
     * own independent rate limit for repeat calls on different days.
     */
    internal const val WARN_SHOWN_DEDUP_WINDOW_MS = 10L * 60 * 1000

    /**
     * Records that SOME heads-up warning (police/tax/high-risk-hour) was just
     * shown for [number], so PostCallAdvisor can skip its own notification for
     * the same call. Not called from showOutboundWarning — that fires on the
     * OUTGOING-call path, a structurally different event PostCallAdvisor never
     * overlaps with.
     */
    private fun recordWarningShown(prefs: android.content.SharedPreferences, number: String, now: Long) {
        val key = "warn_shown_last_${SpamCache.hash(prefs, number).take(16)}"
        prefs.edit { putLong(key, now) }
    }

    /**
     * True if a police/tax/high-risk-hour warning was shown for [number] within
     * WARN_SHOWN_DEDUP_WINDOW_MS of [now]. Used by PostCallAdvisor to suppress
     * its own notification when the same call already got a heads-up warning.
     */
    internal fun wasWarnedRecently(prefs: android.content.SharedPreferences, number: String, now: Long): Boolean {
        val key = "warn_shown_last_${SpamCache.hash(prefs, number).take(16)}"
        val last = prefs.getLong(key, 0L)
        return last > 0L && now >= last && now - last < WARN_SHOWN_DEDUP_WINDOW_MS
    }

    /**
     * Prune stale highrisk, outbound, and cross-channel-dedup rate-limit keys
     * from SharedPreferences.
     *
     * Each distinct scam caller that triggers a warning writes one persistent key.
     * Without pruning these accumulate indefinitely. All three prefixes are swept
     * in one pass to avoid separate O(n) prefs.all scans.
     */
    internal fun pruneStaleRateLimitKeys(prefs: android.content.SharedPreferences, now: Long) {
        fun isStale(ts: Long, windowMs: Long): Boolean {
            if (now < ts) return false
            val elapsedMs = now - ts
            return elapsedMs < 0L || elapsedMs >= windowMs
        }
        val stale = prefs.all.entries.filter { (k, v) ->
            when {
                k.startsWith("highrisk_last_") ->
                    v is Long && isStale(v as Long, HIGHRISK_WARN_WINDOW_MS)
                k.startsWith("outbound_warn_ts_") ->
                    v is Long && isStale(v as Long, OUTBOUND_WARN_WINDOW_MS)
                k.startsWith("warn_shown_last_") ->
                    v is Long && isStale(v as Long, WARN_SHOWN_DEDUP_WINDOW_MS)
                else -> false
            }
        }.map { it.key }
        if (stale.isNotEmpty()) {
            prefs.edit { stale.forEach { remove(it) } }
        }
    }

    private fun addFamilyAction(ctx: Context, builder: NotificationCompat.Builder) {
        val familyNum = FamilyCallback.primaryNumber(ctx) ?: return
        val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$familyNum"))
        val pi = PendingIntent.getActivity(
            ctx, 0x0FAB1, dialIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        builder.addAction(0, ctx.getString(R.string.police_warn_family), pi)
    }

    /**
     * Channel factory for all four warning channels.
     *
     * The combination below looks contradictory and is not, so it is worth
     * stating — the original choice carried no comment, and a future reader
     * weighing "should the warnings be louder?" (FEATURE_AUDIT §1-4 / W8) needs
     * to know which parts are deliberate:
     *
     *  - IMPORTANCE_HIGH + CATEGORY_ALARM: earns a heads-up banner and asks the
     *    OS to let it through Do Not Disturb. Correct — a spoofed-police warning
     *    is worthless if DND swallows it, and DND is exactly when an elderly
     *    user is most likely to answer a call they should not.
     *  - enableVibration(true): the one channel of physical signal that works
     *    with the phone held to an ear.
     *  - setSound(null, null): deliberately silent, and NOT a weaker setting
     *    that should be "upgraded". These warnings fire on the warn-but-ring
     *    lanes, i.e. while the phone is ALREADY RINGING. A notification tone on
     *    top of the ringtone is noise competing with noise: it does not add
     *    urgency, it costs the user the moment of clarity in which they are
     *    supposed to read "real police never move you to LINE".
     *
     * So the escalation axis has rungs, not a switch. Sound is at "off" on
     * purpose and should stay there; the only genuinely open rung is the
     * full-screen intent (§1-4), which is a separate decision about
     * interrupting rather than about volume.
     *
     * Note the OS-level asymmetry: importance is honoured only at channel
     * CREATION. If a user later downgrades the channel, nothing here re-asserts
     * it — by design, since overriding a user's explicit notification choice is
     * not a thing this product does.
     */
    private fun ensureChannel(
        ctx: Context, mgr: NotificationManager,
        id: String, name: String, importance: Int
    ) {
        // Notification channels exist only on API 26+; below that
        // NotificationCompat ignores channel ids entirely.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return
        if (mgr.getNotificationChannel(id) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(id, name, importance).apply {
                    enableVibration(true)
                    setSound(null, null)
                }
            )
        }
    }

    private fun notifManager(ctx: Context): NotificationManager? =
        ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
}
