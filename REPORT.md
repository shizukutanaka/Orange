# 第208波 Orange: 経過時間計算の同型 overflow 横断点検 report

## ブランチとコミット

- ブランチ: `lane/orange-overflow`
- 基点: `105a3bd` (`Prune notification timestamps with overflowed ages`)
- `REPORT.md` 自身を同じブランチへコミットすると、レポート内に最終先端ハッシュを書くことは自己参照になり確定できない。最終的なブランチ先端コミットのフルハッシュはセッション最終報告に記載する。

## 結論

現行 main に残る経過時間計算を横断点検した結果、明示入力を持つ pure decision engine `CallDecision` の Wangiri callback 判定に1件、第167波と同じ signed `Long` 減算 overflow を実測で裏取った。`wangiriRingAt = Long.MIN_VALUE` を注入すると、`nowMillis - recentRingAt` が負へ符号反転し、6時間窓内と誤判定されて `RING` であるべき通常国内番号が `SILENCE / WANGIRI_CALLBACK` になった。

本波ではその1箇所だけを修正した。修正は第167波の流儀どおり、減算結果を `elapsedMs` に保存し、`elapsedMs >= 0L && elapsedMs < WANGIRI_WINDOW_MS` を要求する。backward clock 自体の扱い（未来 timestamp は recent にしない）は変えていない。

判断保留中の2件、OutboundKnown の任意追い出しと RepeatCallerTracker の読み込み側上限には触れていない。依存追加、CI 定義変更、公開 API の意味変更、保存形式変更もない。

## 点検方法

1. `app/src/main/java/com/orange/apple/*.kt` を対象に、`currentTimeMillis`、`nowMs - ...`、`elapsed`、`duration`、`expiry`、`timestamp`、`WINDOW_MS`、`TTL_MS`、逆方向減算を正規表現で列挙した。
2. 列挙した各箇所について、timestamp の供給元（persistent store / explicit injected input / upstream filter / internal transient state）を辿り、overflow する入力が判定へ届くかを確認した。
3. 到達可能な pure component boundary では `Long.MIN_VALUE` を使う回帰テストを先に追加し、修正前失敗を実測した。
4. 既存の正の対照（通常の recent timestamp が従来どおり window 内と計算されるテスト）が修正後も通ることを全件実行で確認した。

## 部品 × 経過時間計算 × 結果

| 部品 / 箇所 | 経過時間計算 | 結果 | 根拠 |
|---|---:|---|---|
| `CallDecision` Wangiri callback (`ctx.nowMillis - recentRingAt`) | あり | **同型あり（修正）** | explicit input `wangiriRingAt` で修正前に誤 silence を実測。本波で `elapsedMs` 負値 reject を追加。現行 adapter は `WangiriTracker.snapshot` 経由なので production 経路では既に upstream filter があるが、pure engine の入力境界では誤判定が再現した。 |
| `SilentBlockerService` outbound urgency (`now - mostRecentFlagAt`) | あり | 到達不能 | `mostRecentFlagAt` は `OutboundGuard.flaggedAt` または `WangiriTracker.snapshot` からのみ来る。両方とも同じ減算について `elapsedMs >= 0` と window 上限を済ませた値だけを返すため、overflow する timestamp はここへ届かない。 |
| `WarningNotifier` high-risk rate gate (`now - last`) | あり | 同型なし | `last > 0L` guard が負 timestamp を排除する。非負 epoch 同士の `now - last` は signed overflow しない。未来 timestamp は `now < last` で従来どおり警告抑制側。 |
| `WarningNotifier` outbound rate gate (`now - last`) | あり | 同型なし | 上と同じ。負 timestamp は `last > 0L` で弾かれ、未来 timestamp は backward-clock 抑制になる。 |
| `WarningNotifier.wasWarnedRecently` (`now - last`) | あり | 同型なし | `last > 0L && now >= last` が先に立つ。負 timestamp と backward clock は recent 判定へ進まない。非負 epoch 同士では overflow しない。 |
| `WarningNotifier.pruneStaleRateLimitKeys` | あり | 同型なし（現行） | 第167波 `105a3bd` で `elapsedMs < 0L || elapsedMs >= windowMs` による prune 済み。 |
| `PostCallAdvisor` rate gate (`now - lastShown`) | あり | 同型なし | `lastShown > 0L` guard が負 timestamp を排除。未来 timestamp は従来どおり抑制側。非負 epoch 同士では overflow しない。 |
| `PostCallAdvisor.pruneStaleRateKeys` | あり | 同型なし（現行） | 第167波 `105a3bd` で overflow timestamp を prune する形に修正済み。 |
| `CallStateObserver` short-ring elapsed (`now - ringStart`) | あり | 到達不能 | 通常の正の epoch 同士では overflow せず、backward clock の負値は `1..SHORT_RING_THRESHOLD_MS` に入らず candidate を作らない安全側。符号反転して窓内へ入るには pre-1970 clock と極端な破損 timestamp の組合せが必要で、到達は裏取れなかった。 |
| `CallStateObserver` answered-call duration (`now - answerTime`) | あり | 到達不能 | 通常の正の epoch 同士では overflow せず、backward clock の負 duration は advisor threshold を通らない安全側。short-ring elapsed と同じ条件付き入力は到達を裏取れなかった。 |
| `PauseTile.isPaused` (`pausedUntil - now`) | 逆方向差分あり | 到達不能 | 通常の正の epoch 時計では `pausedUntil` と `now` が非負なので減算 overflow は起きない。符号反転には pre-1970 clock と `Long.MAX_VALUE` 級の破損 `pausedUntil` の組合せが必要で、本波では supported production 状態として到達を裏取れなかった。したがって失敗条件 (a) に従い実装していない。 |
| `SpamCache` expiry stamp (`nowMs + ttlMs`, `nowMs >= stamp`) | 差分なし | 同型なし | read 側は減算ではなく expiry epoch 比較。write 側加算は対象の「時刻差・経過時間」ではなく、現実の epoch-ms と180日TTLでは overflow しない。malformed suffix は既存修正で drop 済み。 |
| `NotificationRateLimiter` rolling window | あり | 同型なし（現行） | `aa3b57f` で `elapsedMs >= 0L` を要求する形に修正済み。 |
| `OutboundGuard.snapshot` | あり | 同型なし（現行） | `aa3b57f` で同じく修正済み。 |
| `RepeatCallerTracker.snapshot` | あり | 同型なし（現行） | `aa3b57f` で同じく修正済み。判断保留中の読み込み側上限には触れていない。 |
| `WangiriTracker.snapshot` | あり | 同型なし（現行） | `817e5e7` で同じく修正済み。 |
| `BlockHistoryStore.load` | あり | 同型なし（現行） | `aa3b57f` で同じく修正済み。 |
| `TrustNotifier` install age | あり | 同型なし（現行） | `9c7e681` で overflow age を trust window 外として扱う形に修正済み。 |
| `WeeklyDigest` install age | あり | 同型なし（現行） | `9c7e681` で overflow age を `Long.MAX_VALUE` 相当の expired age として扱う形に修正済み。 |
| `WeeklyDigest.schedule` / `isHighRiskHour` | 差分なし | 同型なし | `Calendar` による時刻計算で、手動の epoch-ms 経過時間減算ではない。 |
| `OutboundKnown`, `AllowSuffixStore`, `PrefixBlockStore`, `ManualBlock`, transfer/directory/widget/settings 系 | なし | 同型なし | 経過時間・鮮度・再試行間隔の手動減算を持たない。そもそも network retry/backoff 部品はこの repository に存在しない。 |

## 実装した修正

`CallDecision` の Wangiri callback layer で、まず `ctx.nowMillis >= recentRingAt` を確認し、減算結果を `elapsedMs` に入れて、負値なら window 内とみなさないようにした。符号付き `Long` で `now >= ts` の減算が overflow すると結果は負側へ回るため、この負値 reject が第167波と同じ防御になる。

追加した回帰テストは `wangiriRingAt = Long.MIN_VALUE`、通常なら `RING` の JP geographic number `0222211611` を使い、overflow timestamp だけを理由に `WANGIRI_CALLBACK` へ落ちないことを確認する。正の対照は既存の `wangiri_recent_callback_silenced`、E.164/domestic variant の recent callback テストで、修正後も従来どおり `SILENCE / WANGIRI_CALLBACK` になることを全件実行で確認した。

## 検証

実際に実行したものだけを記載する。テスト実行コマンドは baseline、修正前、修正後で同一:

```sh
PATH="$HOME/tools/jdk21/bin:$PATH" GRADLE_LIB="$HOME/tools/gradle-8.14.3/lib" bash tools/run-pure-tests.sh
```

1. 変更前 baseline: `OK (615 tests)` / 0 failures。
2. 回帰テスト追加後・修正前: `Tests run: 616, Failures: 1`。失敗は追加した `wangiri_overflowing_timestamp_does_not_count_as_recent` だけで、`expected:<RING> but was:<SILENCE>`。
3. 修正後: `OK (616 tests)` / 0 failures。
4. `bash tools/check_no_network.sh app/src/main`: pass。
5. `python3 tools/oracle_decision.py`: 31 cases pass。
6. `git diff --check`: pass。
7. `bash tools/check_comprehensive.sh`: privacy/oracle を含む静的 gate 本体は実行できたが、結果は既知の test-count drift で失敗した。実カウント 722 に対し `DEVELOPING.md` と `SPECIFICATION.md` の表記が 711 という既存ドリフトであり、本波の +1 test 以前も 721 vs 711 でずれていた。SDK-free suite の `607` 表示とは別系列のカウントである。

## 自己レビュー

- 重複: 新しい helper や重複実装は増やしていない。既に tracker 群にあるのと同じ `elapsedMs` 判定形を、裏取れた1箇所へだけ適用した。
- 未使用コード: なし。
- 命名: `elapsedMs` は既存修正群と同じ名前で、単位が明確。
- 例外処理: 新たな例外経路はない。 malformed timestamp を例外ではなく「window 外」として扱う従来方針を維持した。
- コメント: 既存コメントは削除していない。変更した式は layer コメントの意味（recent short ring にだけ反応する）と一致する。
- 型: すべて `Long` のまま。narrowing や unsigned 変換は追加していない。
- ログ: 追加していない。screening hot path に新しい I/O はない。
- 性能: 既に行っていた減算を変数へ入れるだけで、追加 scan や allocation はない。
- scope: OutboundKnown / RepeatCallerTracker の保留判断、CI 定義、依存、公開 API、保存形式には触れていない。

## 未検証・残っている事項

- full Gradle `testReleaseUnitTest`、Android 実機、Robolectric 相当の Context/notification 結合動作はこのレーンでは実行していない。検証は repo 指定の SDK-free pure test runnerによるもの。
- `tools/run-pure-tests.sh` の表示する expected steady state は起点時点で `607`、実測 baseline は `615`、本波後は `616` だった。また総 `@Test` 表記は `DEVELOPING.md` / `SPECIFICATION.md` で 711、実カウントは本波後 722 だった。これらは起点時点から存在する横断的な docs/count 同期問題であり、今回の overflow 点検範囲・spec 変更禁止・CI 変更禁止に触れるため、このレーンでは更新していない。
- `PauseTile.isPaused` の pre-1970 clock + 極端な破損値という条件付き overflow は、到達を裏取れなかったため修正していない。もし pre-1970 clock が supported threat model だと判断するなら、clock injectable な pure helper へ分けたうえで別レーン扱いにするのが安全。
- `WarningNotifier` / `PostCallAdvisor` の Android Context を必要とする通知経路そのものは SDK-free runner の対象外。今回はそれらを同型なしと判断した静的根拠を示しただけで、通知表示の結合動作は未検証。

## ループへの還元

1. 分類: 修復済み部品の downstream / pure boundary に残る同型点検漏れ。永続化 tracker を直しても、同じ timestamp を受け取る pure engine が独自に再計算する場合、入力境界側にも同じ overflow 判定が必要。
2. 再発点検: 今回の表のうち、既修正 tracker/store/notifier prune は既存 overflow テストを含む 616 tests が通った。active notification gates は `> 0` guard により同型ではないことを確認した。
3. 次の種: テスト件数表示ドリフト（607 表示 vs 実測 616）を別レーンで同期する候補。もう一つは、PauseTile を含む残りの wall-clock 判定を注入可能な pure helper に分けられるかどうかの設計点検。どちらも本波では実装していない。
