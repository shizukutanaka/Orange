package com.orange.apple

/**
 * Pure call-screening decision engine.
 *
 * Carmack rule: the hot path is a pure function. No Android types, no
 * Context, no reflection, no file I/O, no clock reads. Everything the
 * engine needs is passed in; everything it produces is in the return
 * value. This has three consequences:
 *
 *  1. Unit-testable without Robolectric, without mocks, without reflection.
 *     Tests construct a CallContext and read a Verdict. That's it.
 *
 *  2. Audit-able. An external reviewer can read 200 lines and know every
 *     branch that could cause a call to ring or not ring.
 *
 *  3. Evolvable. New detection rules are new fields on CallContext and new
 *     branches in decide(). The outer SilentBlockerService adapter barely
 *     changes.
 *
 * The adapter (SilentBlockerService) is responsible for:
 *   - extracting the phone number from Call.Details
 *   - reading SharedPreferences into a CallState
 *   - reading TelephonyManager for callee country
 *   - calling decide()
 *   - writing the Verdict back (respondToCall) and updating state
 *
 * Nothing in THIS file touches any of that. That's the whole point.
 */

/** What the engine decides. Mutual exclusion is deliberate. No "maybe". */
enum class Verdict {
    /** Let the call ring. Also used for emergencies, outbound returns, trusted businesses. */
    RING,

    /** Silence the call. Also increments the block counter and triggers notification. */
    SILENCE,
}

/** Why a call was silenced — used for trust notifications and threat model auditing. */
enum class BlockReason {
    SPAM_CACHE,
    FOREIGN_ELEVATED,
    FOREIGN_GENERIC,
    DOMESTIC_SPOOF,
    WANGIRI_CALLBACK,
    CARRIER_VERIFICATION_FAILED,
    WITHHELD_NUMBER,
    PREMIUM_RATE_INTERNATIONAL,
    /** Device DND is active; unknown domestic caller silenced. */
    DND_HONOR,
    /** Repeat-caller velocity: same number called N+ times in T minutes. */
    REPEAT_CALLER,
    /** User explicitly blocked this number via Settings, not derived from any decision layer. */
    MANUAL_BLOCK,
    /**
     * User-defined prefix rule matched (Layer 6b): the caller starts with
     * digits the user chose to block as a range. Ported from Ring in the
     * 2026-11 consolidation; see PrefixRules.kt for the rule semantics.
     */
    PREFIX_RULE,
}

/** Everything the engine learns about ONE incoming call. */
data class CallContext(
    /** E.164-normalized, e.g. "+81901234567" or domestic "09012345678" or short "110". */
    val number: String,

    /** ISO country of the user's SIM, uppercased. "JP"/"US"/null. */
    val calleeCountryIso: String?,

    /** Wall-clock time, injected for deterministic tests. */
    val nowMillis: Long,

    /**
     * True when the carrier's STIR/SHAKEN verification has explicitly FAILED.
     * API 30+ only; defaults to false on older SDKs.
     */
    val verificationFailed: Boolean = false,

    /**
     * True when caller ID is withheld (非通知). Android delivers these as
     * empty or "anonymous" handles. 2025 NPA: ~75.5% of special-fraud
     * first-contacts are phone, withheld-number calls are a common
     * vector for 還付金詐欺 and 架空料金請求詐欺.
     */
    val numberWithheld: Boolean = false,

    /**
     * True when the device DND (Do Not Disturb) filter is TOTAL SILENCE,
     * PRIORITY, or ALARMS ONLY. Injected from NotificationManager.getCurrentInterruptionFilter()
     * in SilentBlockerService. Allows Orange to be more aggressive during
     * user-intentional quiet hours.
     */
    val dndActive: Boolean = false,
)

/** Everything the engine learns about the user's HISTORY. Pure snapshot. */
data class CallState(
    val outboundKnown: Set<String>,
    /**
     * Whether THIS call's number is in the (hashed) spam cache. Resolved by
     * the adapter via SpamCache.contains() so the engine stays pure and never
     * needs to know how the cache is stored (plaintext vs. hashed). See
     * SpamCache for the privacy rationale (arXiv:2304.02810).
     */
    val isSpamCached: Boolean,
    val knownBusinesses: Set<String>,

    /** Pause-tile expiry in wall-clock millis. 0 = not paused. */
    val pausedUntilMillis: Long,

    /**
     * Timestamp of the most recent short ring from the current caller, or null.
     * Pre-computed by SilentBlockerService (which has SharedPreferences access for
     * hash lookups) so the pure decision engine never needs prefs.
     */
    val wangiriRingAt: Long?,

    /**
     * The user's prefix block rules (PrefixBlockStore), consulted at
     * Layer 6b. Loaded by the adapter; the engine only reads the list.
     * Defaults to empty so existing CallState constructions are unaffected.
     */
    val prefixRules: List<PrefixRule> = emptyList(),
)

/** Engine result: what to do, and why. */
data class Decision(
    val verdict: Verdict,
    val reason: BlockReason? = null,
    /**
     * Non-null when the call should RING but the user should see a
     * post-pickup warning.
     */
    val warning: WarnReason? = null,
    /**
     * Optional string payload for the warning notification.
     * For POLICE_IMPERSONATION*: the HQ display name (e.g. "警視庁").
     * Avoids a second map lookup in the adapter.
     */
    val warnPayload: String? = null,
)

/** Post-pickup warning reasons. The call rings, but Orange alerts the user. */
enum class WarnReason {
    POLICE_IMPERSONATION,
    POLICE_IMPERSONATION_HIGH,
    /** Caller ID matches a known tax-authority number (還付金詐欺/税金未納詐欺 target). */
    TAX_AGENCY_IMPERSONATION,
    TAX_AGENCY_IMPERSONATION_HIGH,
    /** Unknown domestic mobile during アポ電 peak hours (09-12, 13-16, 18-20 weekday JST). */
    HIGH_RISK_HOUR_DOMESTIC,
}

/**
 * The one function that decides every call. Read in order — first match wins.
 *
 * Pause's scope, precisely (FEATURE_AUDIT.md §2-3 — the three warning paths
 * used to behave inconsistently; now unified for the two that live inside
 * decide()):
 *
 *   - Police/tax impersonation warning (Layer 9/9b): SURVIVES pause. See the
 *     Layer 2 comment below — deliberate, fixed after being found as a real
 *     gap (a paused user got zero fraud warning, not just zero ring).
 *   - High-risk-hour warning (Layer 15): SURVIVES pause, same rationale —
 *     originally suppressed only as an accidental side effect of Layer 2
 *     short-circuiting before Layer 15 ever ran (not a reviewed decision).
 *     There was no principled reason Orange would protect against 警察庁/
 *     国税庁 impersonation during a paused hour but not against generic
 *     アポ電 risk-hour calls — both exist for the same reason (active-fraud
 *     protection is orthogonal to the call-volume-fatigue relief Pause
 *     provides), so the two are now treated identically.
 *   - Outbound-callback warning (WarningNotifier.showOutboundWarning, driven
 *     from SilentBlockerService.handleOutgoing): NOT PART OF decide() at all.
 *     It fires on every outgoing call regardless of pausedUntilMillis — pause
 *     only affects INCOMING call screening, so this warning is entirely
 *     unaffected by pause in either direction. (Not unified with the above —
 *     it's a structurally different code path, not a warning decide() emits.)
 *
 * If you change Pause's behavior for any warning, update this comment.
 */
fun decide(ctx: CallContext, state: CallState): Decision {
    // Layer 1: Emergency. Absolutely always rings.
    if (EmergencyWhitelist.isEmergency(ctx.number)) return Decision(Verdict.RING)

    // Layer 2: Paused. User asked for silence to stop — respect it for ALL
    // calls including withheld. If pause didn't override withheld, a user
    // expecting a callback from a hospital (restricted ID) who paused Orange
    // would still have that call silenced. Pause means "every call rings."
    //
    // It does NOT mean "every warning goes silent too": Pause exists for
    // call-volume fatigue (too many calls, need an hour of quiet), a different
    // concern from active-fraud protection. A user who pauses Orange to skip a
    // busy afternoon of work calls should not also lose the warning that the
    // next call is spoofing 警察庁/国税庁, or that an unknown mobile is calling
    // during アポ電 peak hours — the call rings either way, so surfacing the
    // warning costs nothing in call-silencing terms and closes a real gap in
    // active-fraud protection. See the KDoc above decide() for the full
    // Pause-scope rationale.
    if (ctx.nowMillis < state.pausedUntilMillis) {
        return govAgencyImpersonationWarning(ctx)
            ?: highRiskHourWarning(ctx)
            ?: Decision(Verdict.RING)
    }

    // Layer 3: Withheld caller ID (非通知). Placed AFTER pause so the user
    // can temporarily allow withheld calls by tapping the Quick Settings tile.
    // An empty number must not reach set-membership layers below (outbound-known
    // or spam-cached would produce false matches on ""), so this layer also
    // acts as a defensive guard.
    if (ctx.numberWithheld) {
        return Decision(Verdict.SILENCE, BlockReason.WITHHELD_NUMBER)
    }

    // Defensive: never let an empty number reach the set-membership layers.
    if (ctx.number.isEmpty()) return Decision(Verdict.RING)

    // Layer 4: Outbound-known. User previously dialed this.
    if (ctx.number in state.outboundKnown) return Decision(Verdict.RING)

    // Layer 5: Bundled business. Known-legit, auto-allowed.
    if (ctx.number in state.knownBusinesses) return Decision(Verdict.RING)

    // Layer 6: User-marked spam. Always block on subsequent attempts.
    if (state.isSpamCached) return Decision(Verdict.SILENCE, BlockReason.SPAM_CACHE)

    // Layer 6b: User prefix rules (ported from Ring, 2026-11). Placement is
    // the design decision: BELOW the trust layers (4 outbound-known,
    // 5 bundled business) and the exact-match spam cache, ABOVE every
    // heuristic layer (wangiri, spoof, foreign, DND, risk-hour). A prefix
    // is a range the user picked — it must never silence a specific
    // number the user demonstrably trusts, and it must never lose to a
    // guess. Empty-number safety: Layers 2/3 and the empty guard above
    // have already returned for withheld/empty numbers, and
    // matchPrefixRule itself refuses an empty number.
    if (matchPrefixRule(ctx.number, ctx.calleeCountryIso, state.prefixRules) != null) {
        return Decision(Verdict.SILENCE, BlockReason.PREFIX_RULE)
    }

    // Layer 7: Wangiri callback. SilentBlockerService pre-computed whether any
    // phone variant of the current caller matches a recent short ring.
    val recentRingAt = state.wangiriRingAt
    if (recentRingAt != null && ctx.nowMillis >= recentRingAt) {
        val elapsedMs = ctx.nowMillis - recentRingAt
        if (elapsedMs >= 0L && elapsedMs < WANGIRI_WINDOW_MS) {
            return Decision(Verdict.SILENCE, BlockReason.WANGIRI_CALLBACK)
        }
    }

    // Layer 8: Domestic spoofing. A number that can't exist in the callee
    // country's numbering plan (each pack's own check — JP:
    // DomesticSpoofDetector, US: NanpSpoofDetector; countries without a
    // pack skip this layer).
    if (CountryPacks.forIso(ctx.calleeCountryIso)?.isImpossibleDomesticNumber(ctx.number) == true) {
        return Decision(Verdict.SILENCE, BlockReason.DOMESTIC_SPOOF)
    }

    // Layer 9/9b: Police HQ and tax-authority number impersonation detection.
    // These numbers MUST ring even when STIR/SHAKEN reports FAILED — a real
    // officer or tax officer calling from their own office phone must not be
    // silenced by Layer 10. This runs BEFORE the STIR/SHAKEN check so that the
    // verification failure can be used to escalate the warning severity rather
    // than block the call. If Layer 10 ran first and silenced on
    // verificationFailed, a real government call with spoofed carrier data
    // would be blocked silently.
    //
    // 2025 ニセ警察詐欺 (9,642件, ¥831.9億円) and 還付金詐欺/税金未納詐欺 both
    // spoof real government representative numbers. We RING with a post-pickup
    // warning instead. The old 0110-tail heuristic was too broad; directory
    // exact-match is correct. Single lookup — result goes into warnPayload so
    // the adapter does not need a second map traversal.
    govAgencyImpersonationWarning(ctx)?.let { return it }

    // Layer 10: STIR/SHAKEN carrier verification failed.
    // Reached only for non-emergency, non-paused, non-withheld, non-outbound,
    // non-business, non-spam, non-wangiri, non-spoof, non-police, non-tax numbers.
    //
    // DORMANT ON JP CARRIERS (as of 2026-07): Japan has not deployed STIR/SHAKEN
    // caller-ID attestation — 総務省 is still at the discussion stage, not
    // rollout. On a JP SIM, callerNumberVerificationStatus therefore effectively
    // never returns VERIFICATION_STATUS_FAILED, so this layer (and the
    // highSeverity escalation of police/tax warnings that also keys off
    // verificationFailed) stays inert in practice. It is intentionally kept as
    // forward-insurance: it activates automatically for calls carried over a
    // network that DOES attest (some inbound roaming / future JP deployment)
    // without any code change. Reacting only to an explicit FAILED (never to
    // "unknown"/"not-verified") is what keeps it safe to leave always-on.
    if (ctx.verificationFailed) {
        return Decision(Verdict.SILENCE, BlockReason.CARRIER_VERIFICATION_FAILED)
    }

    // Layer 11: International premium-rate and network numbers.
    if (ctx.number.startsWith("+")) {
        val prefix = ctx.number.removePrefix("+")
        if (prefix.startsWith("800") || prefix.startsWith("979") ||
            prefix.startsWith("882") || prefix.startsWith("883")) {
            return Decision(Verdict.SILENCE, BlockReason.PREMIUM_RATE_INTERNATIONAL)
        }
        // Caribbean/Atlantic NANP premium area codes (+1-242, +1-876 etc.).
        if (CaribbeanPremiumNANP.isPremiumNANP(ctx.number)) {
            return Decision(Verdict.SILENCE, BlockReason.PREMIUM_RATE_INTERNATIONAL)
        }
    }

    // Layer 12: International + elevated-risk corridor. The elevated-risk
    // set is the callee's country pack's own (risk corridors are relative
    // to the target country); countries without a pack skip this layer.
    if (ctx.number.startsWith("+")) {
        val pack = CountryPacks.forIso(ctx.calleeCountryIso)
        val cc = ScamPrefixSeed.countryCodeOf(ctx.number)
        if (pack != null && cc != null && cc in pack.elevatedRiskCountryCodes) {
            return Decision(Verdict.SILENCE, BlockReason.FOREIGN_ELEVATED)
        }
    }

    // Layer 13: International + foreign-unsolicited.
    // Fix: compare caller's E.164 country code directly against the callee's
    // calling code, rather than mapping through ISO strings.  The old
    // isoOfCountryCode() bridge only covered 16 countries, so calls from
    // Brazil (+55), Thailand (+66), Indonesia (+62), etc. silently rang
    // through. ScamPrefixSeed.countryCodeOf() covers 150+ country codes,
    // so this check now fires for almost any international call.
    if (ctx.number.startsWith("+")) {
        val callerCc = ScamPrefixSeed.countryCodeOf(ctx.number)
        val calleeCc = callingCodeOf(ctx.calleeCountryIso)
        if (callerCc != null && calleeCc != null && callerCc != calleeCc) {
            return Decision(Verdict.SILENCE, BlockReason.FOREIGN_GENERIC)
        }
    }

    // Layer 14: DND honor mode. When the device is in total/priority DND and
    // the call is from an unknown domestic number, silence it. The user has
    // explicitly asked for no interruptions; Orange respects that. Outbound-known
    // and business-bundle layers (above) have already passed legitimate numbers.
    if (ctx.dndActive) {
        return Decision(Verdict.SILENCE, BlockReason.DND_HONOR)
    }

    // Layer 15: Time-of-day risk multiplier for unknown domestic mobile numbers.
    // アポ電 (scam reconnaissance calls) peak in 09:00-12:00, 13:00-16:00, and 18:00-20:00 JST
    // on weekdays, per prefectural police advisory logs + NPA 2025 特殊詐欺白書 §3-2.
    // Unknown 090/080/070/060 numbers during these windows get a soft warning.
    // No new permissions; nowMillis is already injected.
    highRiskHourWarning(ctx)?.let { return it }

    // Layer 16: Allow. Silence-on-uncertainty is how users lose trust.
    return Decision(Verdict.RING)
}

/**
 * Checks the caller number against both government-impersonation-target
 * directories (police HQ/stations, tax authority) and returns a RING decision
 * with the appropriate warning if either matches, or null if neither does.
 *
 * Shared between the pause-time check (Layer 2 — pause never silences these
 * warnings) and the main Layer 9/9b position, so the lookup and severity-
 * escalation logic lives in exactly one place.
 */
private fun govAgencyImpersonationWarning(ctx: CallContext): Decision? {
    // Warn directories are per-country data: only the callee's own pack is
    // consulted (a JP police number must not produce an impersonation
    // warning for a callee in another country, and vice versa). Countries
    // without a pack have no warn directories, so the check abstains.
    val pack = CountryPacks.forIso(ctx.calleeCountryIso) ?: return null
    pack.lookupPolice(ctx.number)?.let { hqName ->
        val warnSeverity = if (ctx.verificationFailed)
            WarnReason.POLICE_IMPERSONATION_HIGH
        else
            WarnReason.POLICE_IMPERSONATION
        return Decision(Verdict.RING, warning = warnSeverity, warnPayload = hqName)
    }
    pack.lookupTax(ctx.number)?.let { taxName ->
        val warnSeverity = if (ctx.verificationFailed)
            WarnReason.TAX_AGENCY_IMPERSONATION_HIGH
        else
            WarnReason.TAX_AGENCY_IMPERSONATION
        return Decision(Verdict.RING, warning = warnSeverity, warnPayload = taxName)
    }
    return null
}

/**
 * Checks whether the caller is an unknown domestic mobile number during
 * アポ電 peak hours, and returns a RING decision with the soft warning if so,
 * or null otherwise.
 *
 * Shared between the pause-time check (Layer 2 — pause no longer silences
 * this warning either, matching govAgencyImpersonationWarning's precedent)
 * and the main Layer 15 position, so the one condition lives in exactly
 * one place.
 */
private fun highRiskHourWarning(ctx: CallContext): Decision? {
    if (isHighRiskHour(ctx.nowMillis) && isUnknownDomesticMobile(ctx.number)) {
        return Decision(Verdict.RING, warning = WarnReason.HIGH_RISK_HOUR_DOMESTIC)
    }
    return null
}

internal val WANGIRI_WINDOW_MS get() = WangiriTracker.WANGIRI_WINDOW_MS

/**
 * Returns true during アポ電 peak hours (weekdays, JST):
 *   Morning:   09:xx–12:xx (HOUR_OF_DAY 9–12)  — elderly at home, daytime scam recon
 *   Afternoon: 13:xx–16:xx (HOUR_OF_DAY 13–16) — post-lunch re-contact calls
 *   Evening:   18:xx–20:xx (HOUR_OF_DAY 18–20) — after-work; working-age family
 *                                                  members can be reached to authorize
 *                                                  transfers (NPA 2025 白書 §3-2)
 * Source: 都道府県警察アドバイザリー (大阪狭山市, 愛知県警, etc.) + NPA 2025 特殊詐欺白書
 */
internal fun isHighRiskHour(nowMillis: Long): Boolean {
    val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Tokyo"))
    cal.timeInMillis = nowMillis
    val dow = cal.get(java.util.Calendar.DAY_OF_WEEK)
    if (dow == java.util.Calendar.SATURDAY || dow == java.util.Calendar.SUNDAY) return false
    val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
    // 09:00-12:59, 13:00-16:59, 18:00-20:59 per police advisory logs + NPA 2025.
    return hour in 9..12 || hour in 13..16 || hour in 18..20
}

/**
 * Returns true for unknown domestic mobile-origin numbers.
 * Prefix check only — no contact lookup (READ_CONTACTS not permitted).
 * 2025 Tobila Oct report: mobile share of scam numbers rose +11 pp MoM.
 * Covers both domestic trunk form ("090...") and E.164 form ("+8190..."),
 * since Android may deliver the same JP mobile number in either format.
 */
internal fun isUnknownDomesticMobile(number: String): Boolean {
    // Domestic trunk form: 090/080/070/060
    if (number.startsWith("090") || number.startsWith("080") ||
        number.startsWith("070") || number.startsWith("060")) return true
    // E.164 JP mobile: +8190/+8180/+8170/+8160
    if (number.startsWith("+8190") || number.startsWith("+8180") ||
        number.startsWith("+8170") || number.startsWith("+8160")) return true
    // Carrier-mangled E.164: some carriers keep the domestic leading zero after "+81",
    // delivering "+81090..." instead of "+8190...". Convert to domestic first.
    if (number.startsWith("+810")) {
        val rest = number.removePrefix("+81")  // "+81090..." → "090..."
        if (rest.startsWith("090") || rest.startsWith("080") ||
            rest.startsWith("070") || rest.startsWith("060")) return true
    }
    return false
}

/**
 * Maps a callee's ISO country code to the ITU calling code for that country.
 * Used only to determine whether an incoming international call is from the
 * callee's own country. Keeping this small (homebase countries only) is
 * intentional — for exotic callee countries the layer simply doesn't fire,
 * which is the conservative safe default.
 */
internal fun callingCodeOf(iso: String?): String? = when (iso) {
    "JP" -> "81"; "US" -> "1"; "CA" -> "1";  "KR" -> "82"; "CN" -> "86"
    "GB" -> "44"; "DE" -> "49"; "FR" -> "33"; "AU" -> "61"; "NZ" -> "64"
    "IN" -> "91"; "BR" -> "55"; "TH" -> "66"; "ID" -> "62"
    "TW" -> "886"; "HK" -> "852"; "SG" -> "65"; "MY" -> "60"
    else -> null
}

/**
 * Whether a SILENCE for this reason should be remembered in the spam cache so a
 * repeat call from the same number is silenced instantly by the cheap Layer-6
 * lookup, rather than re-derived through every layer.
 *
 * CONTEXTUAL silences are excluded — their block condition is temporary and may
 * clear on its own without user action:
 *
 *  - DND_HONOR: silenced because the device was in Do Not Disturb. Caching
 *    would keep the number silenced after the user turns DND off.
 *
 *  - REPEAT_CALLER: silenced because the same number called N+ times in 60 min.
 *    The 60-minute window expires naturally. Caching would permanently block a
 *    legitimate urgent caller (e.g. an elderly parent who couldn't get through)
 *    even after the velocity window clears; the user would have to Restore manually.
 *
 * All other reasons reflect a PERSISTENT property of the number and are safe to cache.
 */
/**
 * Should a cache entry created by this reason EXPIRE?
 *
 * `isCacheableSilence` answers "may we remember this at all". This answers the
 * separate question "for how long is the judgement still true", and the two are
 * not the same, because the reasons fall into two kinds:
 *
 *  - **Permanent properties of the number itself.** A number that violates the
 *    MIC numbering plan will still violate it next year; a premium-rate range is
 *    premium-rate by allocation. Re-deciding these yearly buys nothing, so they
 *    never expire.
 *  - **Situational judgements that were true at the time.** "The carrier failed
 *    to attest this call" depends on the carrier's configuration.
 *    "International, and you have never dialled it" merely means the number was
 *    absent from outbound history at that moment. Both can stop being true
 *    without the number changing hands at all.
 *
 * And numbers DO change hands. The FCC puts US reassignment at ~35M numbers a
 * year (~10% of all numbers) with as little as a 45-day aging period; 総務省
 * targets ~3 years for unused JP mobile numbers, with reported real-world
 * cancellation→reuse intervals as short as a few months. So a scammer's
 * abandoned number can belong to an ordinary person within months, and an entry
 * that never expires goes on silencing that new owner indefinitely.
 *
 * That failure is invisible from both sides: the caller is never told they were
 * blocked, and the user cannot notice a call that never rings. Silence is
 * unobservable, so this never self-corrects — which is exactly why it needs a
 * clock rather than user vigilance. (See docs/FEATURE_AUDIT.md §1-8.)
 *
 * Explicit user intent — SPAM_CACHE (they blocked it) and MANUAL_BLOCK (they
 * typed it in) — is never expired. Forgetting what the user deliberately told us
 * would be its own bug.
 */
internal fun isExpiringSilence(reason: BlockReason): Boolean = when (reason) {
    // Situational — the judgement can go stale while the number stays the same.
    BlockReason.CARRIER_VERIFICATION_FAILED -> true
    BlockReason.FOREIGN_GENERIC             -> true
    // Permanent properties of the number / allocation.
    BlockReason.DOMESTIC_SPOOF              -> false
    BlockReason.PREMIUM_RATE_INTERNATIONAL  -> false
    BlockReason.FOREIGN_ELEVATED            -> false
    BlockReason.WANGIRI_CALLBACK            -> false
    // Explicit user intent — never forget on a timer.
    BlockReason.SPAM_CACHE                  -> false
    BlockReason.MANUAL_BLOCK                -> false
    // Never cached in the first place (isCacheableSilence == false), so the
    // value is moot; stated explicitly for the same reason as DND_HONOR.
    BlockReason.PREFIX_RULE                 -> false
    // Never cached in the first place (isCacheableSilence == false), so the
    // value is moot; stated explicitly so a new enum entry breaks the build here
    // too and forces the author to classify it.
    BlockReason.DND_HONOR                   -> false
    BlockReason.REPEAT_CALLER               -> false
    BlockReason.WITHHELD_NUMBER             -> false
}

internal fun isCacheableSilence(reason: BlockReason): Boolean = when (reason) {
    // Contextual silences — must NOT be cached (see block comment above).
    BlockReason.DND_HONOR       -> false
    BlockReason.REPEAT_CALLER   -> false
    // Persistent-property silences — safe to cache so repeat calls are fast-pathed.
    BlockReason.SPAM_CACHE                  -> true
    BlockReason.FOREIGN_ELEVATED            -> true
    BlockReason.FOREIGN_GENERIC             -> true
    BlockReason.DOMESTIC_SPOOF              -> true
    BlockReason.WANGIRI_CALLBACK            -> true
    BlockReason.CARRIER_VERIFICATION_FAILED -> true
    // WITHHELD_NUMBER: number is always "" for withheld calls, and the guard
    // `number.isNotEmpty()` in SilentBlockerService already prevents caching.
    // If that guard were ever relaxed, all withheld calls would hash identically
    // (SHA-256 of just the salt), permanently blocking ALL withheld numbers after
    // one false-positive Restore. Explicitly false to make the invariant visible.
    BlockReason.WITHHELD_NUMBER             -> false
    BlockReason.PREMIUM_RATE_INTERNATIONAL  -> true
    // MANUAL_BLOCK is never produced by decide() itself — ManualBlock.block()
    // writes directly into SpamCache — so this branch is moot in practice.
    // True for consistency: a manual block is the most persistent kind of
    // property a number can have (explicit, permanent user intent).
    BlockReason.MANUAL_BLOCK                -> true
    // PREFIX_RULE: the judgement belongs to the RULE, not to this number.
    // Caching would keep the number silenced after the user deletes the
    // rule, and would silently narrow a range rule into a permanent
    // exact block of whichever number happened to match first.
    BlockReason.PREFIX_RULE                 -> false
    // NOTE: adding a new BlockReason enum entry will cause a compile error here,
    // forcing the author to decide whether it should be cached or not.
}

/**
 * Returns the set of equivalent forms of a phone number: the number itself
 * plus its domestic↔E.164 counterpart, given the home country's calling code.
 *
 * Why this exists: a user dials (or registers) a number in domestic form
 * ("09012345678"), but Android delivers the matching INCOMING call in E.164
 * ("+819012345678"). Without variant matching, the outbound-known / family
 * trusted-set lookup misses, and a number the user explicitly trusts gets
 * silenced. By checking every variant of the incoming number against the
 * trusted set, either stored form matches.
 *
 * Only the home calling code is expanded — a "0"-led number is treated as a
 * domestic trunk-prefix number for that country. For null callingCode (unknown
 * SIM country) only the number itself is returned, the conservative default.
 */
internal fun phoneVariants(number: String, callingCode: String?): Set<String> {
    if (number.isEmpty()) return emptySet()
    val out = linkedSetOf(number)
    if (callingCode != null) {
        when {
            // domestic trunk form → E.164: "09012345678" → "+819012345678"
            number.startsWith("0") && !number.startsWith("+") ->
                out.add("+$callingCode${number.substring(1)}")
            // E.164 → domestic trunk form: "+819012345678" → "09012345678".
            // Some carriers deliver "+810XXXXXXXXX" (leading zero kept after +81).
            // In that case removePrefix("+81") already starts with "0", so we must
            // not prepend another "0" — mirror the logic in PoliceStationDirectory.lookup().
            number.startsWith("+$callingCode") -> {
                val rest = number.removePrefix("+$callingCode")
                out.add(if (rest.startsWith("0")) rest else "0$rest")
            }
        }
    }
    return out
}
