package com.orange.apple

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.content.edit

/**
 * Apple philosophy: trust is earned, then invisible.
 *
 * Days 1–7: every block shows a silent notification with one action — "Restore."
 *           Tap = number added to outbound-known set, future calls allowed.
 * Day 8+:   minimal drawer-only notification (no sound, no heads-up) with
 *           "Restore" action; collapses into a group summary after 3 blocks.
 *           A weekly digest fires Sunday 09:00 local: "Orange silenced 12
 *           unwanted calls this week." After 8 weeks, switches to monthly
 *           (first Sunday of each month) — never stops, because fraud
 *           awareness decays in 6–8 week cycles (LY Corp 2023).
 *
 * This mirrors how AirPods pair: flashy the first time, invisible after.
 *
 * Prior version had:
 *  - Per-block expandable notification with country flag, confidence %, block reason
 *  - "Report to community" button
 *  - Sound + vibration options in settings
 * All of that undermined the core promise ("your phone stops ringing").
 * A blocked call that still notifies you is just a quieter ring.
 */
object TrustNotifier {

    private const val CHANNEL_TRUST = "orange_trust"
    private const val CHANNEL_ONGOING = "orange_ongoing"
    const val TRUST_PERIOD_MS = 7L * 24 * 60 * 60 * 1000
    const val KEY_INSTALL_TS = "install_ts"

    fun maybeNotify(ctx: Context, blockedNumber: String) {
        val prefs = ctx.getSharedPreferences(SilentBlockerService.PREFS, Context.MODE_PRIVATE)
        // Synchronized on the object to prevent a TOCTOU race where two threads
        // both read installTs=0, both write different timestamps, and the second
        // write silently shifts the trust-window start forward.
        val installTs = synchronized(this) {
            prefs.getLong(KEY_INSTALL_TS, 0L).let {
                if (it == 0L) System.currentTimeMillis().also { now ->
                    prefs.edit { putLong(KEY_INSTALL_TS, now) }
                } else it
            }
        }

        val now = System.currentTimeMillis()
        val trustAgeMs = now - installTs
        val withinTrustWindow = now >= installTs && trustAgeMs >= 0L && trustAgeMs < TRUST_PERIOD_MS
        if (!withinTrustWindow) {
            // After the trust window: show a minimal background notification with
            // a "Restore" action so users can still recover false positives.
            // No sound, no vibration, no heads-up — just drawer presence.
            maybeNotifyPostTrust(ctx, blockedNumber)
            return
        }

        ensureChannel(ctx, CHANNEL_TRUST, ctx.getString(R.string.notif_channel_trust),
            NotificationManager.IMPORTANCE_LOW)

        val restoreIntent = Intent(ctx, RestoreReceiver::class.java).apply {
            putExtra(EXTRA_NUMBER, blockedNumber)
        }
        val notifId = notifIdFor(blockedNumber)
        val restorePi = PendingIntent.getBroadcast(
            ctx, notifId, restoreIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val restoreAndCallPi = PendingIntent.getBroadcast(
            ctx, notifId xor RC_SUFFIX_CALL,
            Intent(ctx, RestoreReceiver::class.java).apply {
                putExtra(EXTRA_NUMBER, blockedNumber)
                putExtra(EXTRA_DIAL_AFTER, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(ctx, CHANNEL_TRUST)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call_forward)
            .setContentTitle(ctx.getString(R.string.notif_title))
            .setContentText(PhoneNumbers.mask(blockedNumber))
            .addAction(0, ctx.getString(R.string.notif_action_restore), restorePi)
            .addAction(0, ctx.getString(R.string.notif_action_restore_and_call), restoreAndCallPi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        mgr.notify(notifId, notif)
    }

    /**
     * Post-trust-window block notification.
     * Silent, no heads-up. Collapses into a single "N calls silenced — tap to review" summary
     * after 3 blocks to avoid notification spam. Always has a "Restore" action and a
     * "Review history" content-tap that opens HistoryActivity.
     */
    private fun maybeNotifyPostTrust(ctx: Context, blockedNumber: String) {
        ensureChannel(ctx, CHANNEL_ONGOING, ctx.getString(R.string.notif_channel_ongoing),
            NotificationManager.IMPORTANCE_MIN)

        val historyIntent = Intent(ctx, HistoryActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val historyPi = PendingIntent.getActivity(
            ctx, 0x015700, historyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val restoreIntent = Intent(ctx, RestoreReceiver::class.java).apply {
            putExtra(EXTRA_NUMBER, blockedNumber)
        }
        val notifId = notifIdFor(blockedNumber)
        val restorePi = PendingIntent.getBroadcast(
            ctx, notifId, restoreIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val restoreAndCallPi = PendingIntent.getBroadcast(
            ctx, notifId xor RC_SUFFIX_CALL,
            Intent(ctx, RestoreReceiver::class.java).apply {
                putExtra(EXTRA_NUMBER, blockedNumber)
                putExtra(EXTRA_DIAL_AFTER, true)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ONGOING)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call_forward)
            .setContentTitle(ctx.getString(R.string.notif_title))
            .setContentText(PhoneNumbers.mask(blockedNumber))
            .setContentIntent(historyPi)
            .addAction(0, ctx.getString(R.string.notif_action_restore), restorePi)
            .addAction(0, ctx.getString(R.string.notif_action_restore_and_call), restoreAndCallPi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setGroup("orange_blocks")
            .build()

        val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        mgr.notify(notifId, notif)
        postGroupSummary(ctx, mgr, historyPi)
    }

    /**
     * Android requires an explicit group-summary notification for the group to
     * visually collapse in the notification shade. Without it, setGroup() is a
     * no-op from the user's perspective — each block appears as a separate card.
     * This posts (or updates) a summary every time a new post-trust block fires.
     */
    private fun postGroupSummary(
        ctx: Context,
        mgr: NotificationManager,
        historyPi: PendingIntent
    ) {
        // notification.group is the raw group key without Android's package prefix
        // (groupKey includes the package name, making endsWith() fragile).
        // activeNotifications is API 23+ and minSdk is 24, so no
        // version check is needed here.
        val count = mgr.activeNotifications.count {
            it.notification.group == "orange_blocks" && it.id != NOTIF_ID_SUMMARY
        }
        val summaryCount = count.coerceAtLeast(1)
        val summaryText = ctx.resources.getQuantityString(
            R.plurals.notif_summary_text, summaryCount, summaryCount)
        val summary = NotificationCompat.Builder(ctx, CHANNEL_ONGOING)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call_forward)
            .setContentTitle(ctx.getString(R.string.app_name))
            .setContentText(summaryText)
            .setContentIntent(historyPi)
            .setAutoCancel(false)
            .setGroup("orange_blocks")
            .setGroupSummary(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
        mgr.notify(NOTIF_ID_SUMMARY, summary)
    }

    /**
     * Deterministic notification ID for a given number. Uses a 31-bit mix of
     * the number's characters to reduce PendingIntent request-code collisions.
     * Plain String.hashCode() collides in theory; the XOR-shift step reduces
     * the probability while remaining deterministic and stable per number.
     */
    fun notifIdFor(number: String): Int {
        var h = number.hashCode()
        h = h xor (h ushr 16)
        h *= -0x45d9f3b
        h = h xor (h ushr 16)
        return h and Int.MAX_VALUE  // keep positive for notification IDs
    }

    private fun ensureChannel(ctx: Context, id: String, name: String, importance: Int) {
        // Notification channels exist only on API 26+; below that
        // NotificationCompat ignores channel ids entirely.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) return
        val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (mgr.getNotificationChannel(id) == null) {
            mgr.createNotificationChannel(NotificationChannel(id, name, importance).apply {
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
            })
        }
    }

    const val EXTRA_NUMBER = "num"
    const val EXTRA_DIAL_AFTER = "dial"
    // XOR suffix for the "Restore & Call" PendingIntent request code. Must differ from
    // the base notifId (used for plain Restore) so Android stores two distinct PendingIntents.
    internal const val RC_SUFFIX_CALL = 0x0CA11  // "CALL" mnemonic
    private const val NOTIF_ID_SUMMARY = 0x0B10C5  // "BLOCKS" mnemonic
}

/**
 * Restore action: user says "that wasn't spam."
 * We don't argue and we don't ask for feedback — the number moves into the
 * outbound-known set, which Layer 4 checks before any silencing layer, so it
 * rings from then on.
 *
 * "Forever" with one honest asterisk: that set is bounded at
 * SilentBlockerService.MAX_OUTBOUND_ENTRIES (1,000) with FIFO eviction, so an
 * entry is only lost after a thousand further distinct numbers are dialled or
 * restored. For this product's users that is effectively permanent, but the
 * bound is real and the KDoc should not claim an absolute the code does not
 * provide.
 */
class RestoreReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val n = intent.getStringExtra(TrustNotifier.EXTRA_NUMBER) ?: return
        val prefs = ctx.getSharedPreferences(SilentBlockerService.PREFS, Context.MODE_PRIVATE)
        // Bounded write via OutboundKnown: a restore is subject to the
        // same MAX_OUTBOUND_ENTRIES cap as a dial (see this class's
        // KDoc) — adding the hash directly here used to bypass it.
        OutboundKnown.addHash(prefs, SpamCache.hash(prefs, n))
        // SpamCache stores salted SHA-256 hashes — remove via the cache API so the
        // hash (not the plaintext string) is actually erased. Direct KEY_SPAM removal
        // of the plaintext would always be a no-op and leave Layer 6 permanently armed.
        // Remove ALL domestic↔E.164 variants: SilentBlockerService now stores both
        // forms when blocking so that Layer-6 hits regardless of delivery format.
        // Without removing all variants, the un-removed form re-blocks the number.
        val simIso = (ctx.getSystemService(Context.TELEPHONY_SERVICE)
            as? android.telephony.TelephonyManager)?.let {
                it.simCountryIso?.takeIf { s -> s.isNotEmpty() }
                    ?: it.networkCountryIso?.takeIf { s -> s.isNotEmpty() }
            }?.uppercase(java.util.Locale.ROOT)
        val cc = callingCodeOf(simIso)
        phoneVariants(n, cc).forEach { v -> SpamCache.remove(prefs, v) }
        // Clear the OutboundGuard entry: a Restore is explicit trust, so the
        // outbound-warning ("recently flagged") must not fire when the user calls back.
        OutboundGuard.forget(prefs, n, System.currentTimeMillis())
        val mgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        mgr.cancel(TrustNotifier.notifIdFor(n))

        // Confirmation toast — closes the loop competitors (Hiya, Whoscall)
        // leave open. User tapped Restore; they should see the receipt.
        android.widget.Toast.makeText(
            ctx,
            ctx.getString(R.string.toast_restored),
            android.widget.Toast.LENGTH_SHORT
        ).show()

        // "Restore & Call": open the dialer pre-filled with the number.
        // ACTION_DIAL (not ACTION_CALL) so the user confirms before the call
        // is placed — no CALL_PHONE permission needed, and the user retains control.
        if (intent.getBooleanExtra(TrustNotifier.EXTRA_DIAL_AFTER, false)) {
            val dialIntent = android.content.Intent(
                android.content.Intent.ACTION_DIAL,
                android.net.Uri.parse("tel:$n")
            ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
            ctx.startActivity(dialIntent)
        }
    }
}
