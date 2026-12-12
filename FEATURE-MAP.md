# Orange — Feature Map

Measured from the current code (main @ 43aceaa, app versionName 1.6.0 /
versionCode 3, applicationId `com.orange.apple`, minSdk 24, targetSdk 35).
Every identifier below was grep-verified against the sources. Values counted
from code are labelled "design value"; anything that needs a real device is
marked **unverified**.

Orange is an Android call-screening app: no account, no network
(`INTERNET` is not requested), no contacts access (`READ_CONTACTS` is not
requested). The only permissions in `AndroidManifest.xml` are
`POST_NOTIFICATIONS` and `RECEIVE_BOOT_COMPLETED`.

## 1. Feature list

### 1.1 Entry points (AndroidManifest.xml components)

| Feature | How it is reached | Identifier | Notes |
|---|---|---|---|
| Onboarding / protection start | Launcher icon (MAIN/LAUNCHER) | `OnboardingActivity` (`ProtectScreen`) | Skips straight to silent finish if the role is already held (`RoleMonitor.isRoleHeld`) |
| Call screening | System binds it as the call-screening role holder | `SilentBlockerService : CallScreeningService`, `onScreenCall` | `BIND_SCREENING_SERVICE`; the product's core |
| Block history screen | Widget tap, weekly-digest notification, Settings link | `HistoryActivity` (`HistoryScreen`) | Not exported |
| Settings screen | History footer link, family tile when unset, first-setup prompt | `SettingsActivity` (`SettingsScreen`) | Not exported |
| Cold-start warmup | App process start (ContentProvider) | `EngineWarmup`, authority `${applicationId}.warmup` | Pre-loads CSV directories so the first `onScreenCall` hits memory |
| Block-notification Restore action | "Restore" action on a block notification | `RestoreReceiver` (in `TrustNotifier.kt`) | Has the full number; removes the exact `SpamCache` hash |
| Home-screen widget | Launcher widget picker | `OrangeWidget : AppWidgetProvider`, layout `widget_orange.xml` | Shows block count + role state |
| Role-loss watcher | BOOT_COMPLETED / MY_PACKAGE_REPLACED | `RoleMonitorReceiver` | Updates the widget glyph only; no notification |
| Phone-state observer | PHONE_STATE broadcast | `CallStateObserver` | Wangiri short-ring detection + outbound logging; no `READ_PHONE_STATE` |
| Weekly digest | Alarm scheduled at setup | `WeeklyDigest.schedule` / receiver `WeeklyDigest` | Sunday 09:00 local |
| Pause tile | Quick Settings tile | `PauseTile : TileService` | 1-hour pause |
| Family callback tile | Quick Settings tile | `FamilyCallbackTile : TileService` (in `FamilyCallback.kt`) | One-tap dial to the primary family number |

### 1.2 Onboarding screen (`OnboardingActivity`)

| Feature | How it is reached | Identifier | Notes |
|---|---|---|---|
| Protect button | The only UI: a white circle (220.dp) on an orange screen | `ProtectScreen`, tap handler `requestScreeningRole`; label `R.string.cta_protect`, TalkBack text `R.string.cta_protect_description` | Tap fires haptic CONFIRM (API 30+) |
| Role request | Tap the circle | `RoleManager.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)` via `roleLauncher` | Declining keeps the screen for retry |
| Notification permission | Automatically after the role settles | `notifPermLauncher` (`POST_NOTIFICATIONS`, API 33+) | Result ignored; silencing works without it, warnings don't |
| Setup completion | Automatic | `completeSetup`: sets `TrustNotifier.KEY_INSTALL_TS` once, calls `WeeklyDigest.schedule`, opens `SettingsActivity` once if family numbers were never prompted | 340 ms delayed finish |

### 1.3 Decision engine (`CallDecision.kt`)

Single entry: `decide(ctx: CallContext, state: CallState): Decision`.
Outcomes: `Verdict.RING` / `Verdict.SILENCE` (+ `BlockReason`), or RING with a
`WarnReason`. First match wins, in this order:

| # | Layer | Identifier | Effect |
|---|---|---|---|
| 1 | Emergency bypass | `EmergencyWhitelist.isEmergency` | Always RING (110/118/119/189/171 from the JP pack plus 911/112/999/000 and E.164 forms) |
| 2 | Pause | `PauseTile.isPaused` (prefs key `paused_until`) | RING — except Layers 9/9b/15 warnings, which deliberately survive pause |
| 3 | Withheld caller ID | `BlockReason.WITHHELD_NUMBER` | SILENCE |
| 4 | Outbound-known | `CallState.outboundKnown` | RING |
| 5 | Business bundle | `CallState.knownBusinesses`, `BusinessDirectoryBundle` | RING |
| 6 | Spam cache | `CallState.isSpamCached`, `SpamCache.contains` | SILENCE / `SPAM_CACHE` |
| 6b | User prefix rules | `PrefixBlockStore`, `PrefixRules` (`canonicalPrefixRule`) | SILENCE / `PREFIX_RULE`; below every trust layer, above every guess |
| 7 | Wangiri callback | `CallState.wangiriRingAt` (pre-computed by the adapter from `WangiriTracker`) | SILENCE / `WANGIRI_CALLBACK` |
| 8 | Domestic spoofing | `DomesticSpoofDetector`, `CountryPack.isImpossibleDomesticNumber` | SILENCE / `DOMESTIC_SPOOF` |
| 9 | Police impersonation | `PoliceStationDirectory.lookup`, `govAgencyImpersonationWarning` | RING + `WarnReason.POLICE_IMPERSONATION` (STIR/SHAKEN FAILED → `POLICE_IMPERSONATION_HIGH`) |
| 9b | Tax-agency impersonation | `TaxAgencyDirectory.lookup` | RING + `WarnReason.TAX_AGENCY_IMPERSONATION` (`_HIGH` likewise) |
| 10 | Carrier verification failed | STIR/SHAKEN verification status (API 30+) | SILENCE / `CARRIER_VERIFICATION_FAILED`; dormant on JP carriers |
| 11 | Premium-rate international | `CaribbeanPremiumNANP` + prefixes +800/+979/+882/+883 | SILENCE / `PREMIUM_RATE_INTERNATIONAL` |
| 12 | Foreign elevated-risk | `CountryPack.elevatedRiskCountryCodes` | SILENCE / `FOREIGN_ELEVATED` |
| 13 | Foreign generic | any other international number not outbound-known | SILENCE / `FOREIGN_GENERIC` |
| 14 | DND honor | device Do Not Disturb state in `CallContext` | SILENCE / `DND_HONOR` (unknown domestic only) |
| 15 | High-risk hour | `isHighRiskHour` + `isUnknownDomesticMobile` | RING + `WarnReason.HIGH_RISK_HOUR_DOMESTIC` |
| 16 | Default | — | RING |

Adapter checks in `SilentBlockerService.onScreenCall`, outside `decide()`:

| Check | Identifier | Notes |
|---|---|---|
| Allow-suffix recovery | `AllowSuffixStore.isAllowed` | Runs before the engine; a match always rings |
| Repeat-caller velocity | `RepeatCallerTracker.record` / `isRepeatOffender` | SILENCE / `BlockReason.REPEAT_CALLER` |
| Outgoing-call handling | `SilentBlockerService.handleOutgoing` | Records the dialled number (feeds Layer 4) and drives `OutboundGuard` → `WarningNotifier.showOutboundWarning` when calling back a recently blocked number |
| On SILENCE | `BlockHistoryStore.record`, `TrustNotifier`, `SpamCache.add` (only for `isCacheableSilence` reasons) | Then `respondToCall` |

### 1.4 History screen (`HistoryActivity`)

| Feature | How it is reached | Identifier | Notes |
|---|---|---|---|
| Blocked-call list | Open the screen | `BlockHistoryStore.load` | Masked numbers (`****` + last 4 digits), newest first, repeat count badge `N×` (MANUAL_BLOCK rows excluded from the count) |
| Allow (false-positive recovery) | "Allow" button on a card (`R.string.history_action_allow`) | `AllowSuffixStore.allow` + `BlockHistoryStore.remove`, committed only after the snackbar Undo window (`SnackbarResult.ActionPerformed` = undo) | Hidden only for `WITHHELD_NUMBER` and `DOMESTIC_SPOOF` (`canAllow` denylist in `HistoryCard`) |
| Police consultation banner | Top card on the list | `ConsultBanner`; dials `#9110` via `Intent.ACTION_DIAL, tel:%239110` | `R.string.postcall_action_9110` |
| Open Settings | Footer link (`R.string.history_open_settings`) | starts `SettingsActivity` | — |

### 1.5 Settings screen (`SettingsActivity.SettingsScreen`, top to bottom)

| Section | What the user does | Identifier | Notes |
|---|---|---|---|
| Family numbers | Type a number in slot 1–3, Save (or IME Done) | `FamilyCallback.setNumber` / `clearNumber`, prefs keys `family_<slot>` (`FamilyCallback.KEY_PREFIX`), input normalised by `PhoneNumbers.normalize` | `FamilyCallback.MAX_SLOTS = 3`; invalid number shows `R.string.settings_invalid_number` |
| Block history | Tap the card | starts `HistoryActivity` | — |
| Block a number | Type a number, tap Block | `ManualBlock.block` → `ManualBlock.Result` (`BLOCKED` / `ALREADY_TRUSTED` / `INVALID`) | Also writes a `MANUAL_BLOCK` history row |
| Block by prefix | Type a prefix, tap Add; revoke per row | `canonicalPrefixRule`, `PrefixBlockStore.add` / `remove` / `list` | Row label distinguishes `PrefixRule.SCOPE_NATIONAL` vs `SCOPE_E164` |
| Check a number | Type a number, tap Check | `NumberInspector.inspect` → `NumberInspector.Result` (`Kind`: TOLLFREE / IP_PHONE / MOBILE / NAVI_DIAL / FIXEDLINE / INTERNATIONAL / OTHER / INVALID) | Verdict precedence mirrors the engine: spam cache → prefix rule → JP spoof → clear |
| Block list transfer | Export / Import buttons | `BlockListTransfer.exportJson` / `importText`, via clipboard (`LocalClipboardManager`) | Schema v1 JSON; import reports added rules, blocked numbers, and skipped allow/reports/protected counts |
| Allowed numbers | Revoke per row | `AllowSuffixStore.listAllowed` / `revoke` | Shows the 4-digit suffixes recovered from History |
| Footer | Read-only | `ProtectionDataVersion.LAST_UPDATED` | Currently `"2026-04"` |

### 1.6 Widget and Quick Settings tiles

| Surface | Behaviour | Identifier | Notes |
|---|---|---|---|
| Widget | Shows total silenced count (`w_number`) + caption (`w_caption`); tap opens History if the role is held, Onboarding otherwise | `OrangeWidget.buildViews`, tap target `R.id.widget_root`, count from prefs `SilentBlockerService.KEY_COUNT` | Role loss changes the glyph via `RoleMonitor` (prefs key `role_held`) |
| Pause tile | Tap → all calls ring for exactly 1 hour (`paused_until = now + 60*60*1000`), tap again to resume | `PauseTile.onClick`, `PauseTile.isPaused` | Sanity cap `MAX_PAUSE_MS` = 2 h against clock tampering |
| Family tile | Tap → dial the primary family number; if none is set, opens Settings | `FamilyCallbackTile.onClick`, `FamilyCallback.dialPrimary` / `primaryNumber` | — |

### 1.7 Notifications

| Channel id | Producer | When |
|---|---|---|
| `orange_trust` | `TrustNotifier` | Block notifications during the 7-day trust window (`TRUST_PERIOD_MS`, from prefs `install_ts`) |
| `orange_ongoing` | `TrustNotifier` | Block summary after the trust window (group `orange_blocks`) |
| `orange_police_warn` | `WarningNotifier.showPoliceWarning` | Layer 9 match (rings, warns) |
| `orange_tax_warn` | `WarningNotifier.showTaxAgencyWarning` | Layer 9b match (rings, warns) |
| `orange_highrisk` | `WarningNotifier.showHighRiskHourWarning` | Layer 15 match |
| `orange_outbound_warn` | `WarningNotifier.showOutboundWarning` | Calling back a recently blocked number; `urgent` inside `OutboundGuard.ACTIVE_SCAM_WINDOW_MS` (15 min) |
| `orange_postcall` | `PostCallAdvisor.maybeShow` | Answered an unknown number for > 30 s (`THRESHOLD_MS`); at most once per number per 24 h (`WINDOW_MS`) |
| `orange_digest` | `WeeklyDigest` | Sunday 09:00 local: weekly for the first 8 weeks, monthly after; also the once-per-episode "protection has stopped" notice (`KEY_ROLE_LOST_NOTIFIED`) |

All notifications pass through `NotificationRateLimiter`:
max 5 per 5-minute window (`MAX_NOTIFS_PER_WINDOW`, `WINDOW_MS`).

## 2. Core flow — first success (design values from code; on-device run **unverified**)

"First success" = protection is active: `SilentBlockerService` is bound as
the call-screening role holder.

| Step | User action | Identifier |
|---|---|---|
| 1 | Install and open the app | `OnboardingActivity` |
| 2 | Tap the white circle | `ProtectScreen` → `requestScreeningRole` |
| 3 | Approve the system role dialog | `RoleManager.ROLE_CALL_SCREENING` |
| 4 | (API 33+ only) Answer the notification-permission dialog — either choice continues | `notifPermLauncher` |
| 5 | Setup completes automatically; the family-number Settings prompt may appear once and can be left blank | `completeSetup` |

Minimum operations: **3 taps** (open, circle, approve), +1 dialog on API 33+.
No account, no form, no network step exists in the flow.

Everyday loop after that: a spam call is silenced → widget count increases →
tap the widget (`R.id.widget_root`) → `HistoryActivity` → per-card **Allow**
if it was a false positive (4 taps from the home screen, design value).

## 3. Limits and constants (all read from code)

| Item | Value | Identifier |
|---|---|---|
| SharedPreferences file | `orange_apple` | `SilentBlockerService.PREFS` |
| Block history kept | 50 entries, 30-day TTL | `BlockHistoryStore.MAX_ENTRIES`, `TTL_MS` |
| Spam cache | 10,000 entries, FIFO, 180-day default TTL | `SpamCache.MAX_ENTRIES`, `DEFAULT_TTL_MS` |
| Outbound-known numbers | 1,000 entries, FIFO | `SilentBlockerService.MAX_OUTBOUND_ENTRIES` |
| Prefix rules | 200 entries | `PrefixBlockStore.MAX_ENTRIES` |
| Allow suffixes | 100 entries, 4-digit suffix | `AllowSuffixStore.MAX`, `SUFFIX_DIGITS` |
| Family slots | 3 | `FamilyCallback.MAX_SLOTS` |
| Wangiri | short ring ≤ 15 s, window 6 h, 64 entries | `WangiriTracker.SHORT_RING_THRESHOLD_MS`, `WANGIRI_WINDOW_MS`, `MAX_ENTRIES` |
| Repeat caller | 4th call within 60 min silences; 64 numbers tracked | `RepeatCallerTracker.N_THRESHOLD = 3`, `WINDOW_MS`, `MAX_ENTRIES` |
| Outbound guard | 64 entries / 24 h window; urgent window 15 min | `OutboundGuard.MAX_ENTRIES`, `WINDOW_MS`, `ACTIVE_SCAM_WINDOW_MS` |
| Pause duration | 1 hour (sanity cap 2 h) | `PauseTile`, `MAX_PAUSE_MS` |
| Notification rate limit | 5 per 5 minutes | `NotificationRateLimiter` |
| Trust window | 7 days from install | `TrustNotifier.TRUST_PERIOD_MS` |
| Post-call advice | call > 30 s, once per number per 24 h | `PostCallAdvisor.THRESHOLD_MS`, `WINDOW_MS` |
| Weekly digest | Sunday 09:00 local; weekly weeks 1–8, monthly after | `WeeklyDigest.schedule`, `WEEK_MS` |
| Police directory | 55 entries (JP pack 54 + US pack 1) | `JpCountryPack.policeDirectory`, `UsCountryPack.policeDirectory`, merged in `PoliceStationDirectory` |
| Tax directory | 2 entries (JP 1 + US 1) | `CountryPack.taxDirectory`, merged in `TaxAgencyDirectory` |
| Business directory | JP 74 rows, US 9 rows (CSV data rows) | `assets/packs/jp/business_directory.csv`, `assets/packs/us/business_directory.csv`, loaded by `BusinessDirectoryBundle` |
| Elevated-risk caller codes | JP pack 20 codes; US pack 1 code (`91`) | `JpCountryPack.elevatedRiskCountryCodes`, `UsCountryPack.elevatedRiskCountryCodes` |
| Block-list transfer | schema `VERSION = 1`; ≤ 5,000 exact numbers, ≤ 200 prefixes per import | `BlockListTransfer.VERSION`, `MAX_BLOCK_EXACT` (= `SpamCache.MAX_ENTRIES / 2`), `MAX_PREFIXES` |
| Transfer JSON depth | max nesting 32 | `MiniJson` `MAX_DEPTH` |
| Spam-hash salt | 16-byte salt, AES/GCM via AndroidKeyStore alias `orange_salt_key` | `SaltVault` |

## 4. How to verify this map

- Pure JVM suite (no Android SDK needed):
  `PATH=/home/hatch/tools/jdk21/bin:$PATH GRADLE_LIB=/home/hatch/tools/gradle-8.14.3/lib bash tools/run-pure-tests.sh`
  — covers the decision engine and the SharedPreferences stores
  (31 of 40 test files; the other 9 need a real SDK and run in CI's
  `./gradlew testReleaseUnitTest`). Result at map creation: see git history
  of this file's commit.
- Static gate incl. doc-drift checks: `bash tools/check_comprehensive.sh`.
- Re-count the directories:
  `grep -c '" to "'` on each pack's `policeDirectory` in
  `JpCountryPack.kt` / `UsCountryPack.kt`; data rows of the CSVs with
  `grep -vc '^\s*\(#\|$\)' app/src/main/assets/packs/*/business_directory.csv`.
- Re-count elevated codes: the `elevatedRiskCountryCodes` setOf in
  `JpCountryPack.kt` (20) and `UsCountryPack.kt` (1).
- Layer order: read `decide()` in `CallDecision.kt` top to bottom — the
  function is the contract ("first match wins").
