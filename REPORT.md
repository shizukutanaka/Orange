# Orange counter/serialized-set measurement report

## ブランチとコミット

- ブランチ: `lane/orange-counter-serialized`
- 実装・検証を確定したコミット: `c447f4c04b0d8254e5f620e88986302b64ebd582`
- `REPORT.md` 自身を同じブランチへコミットすると、レポート内に最終先端ハッシュを書くことは自己参照になり確定できない。最終的なブランチ先端コミットのフルハッシュはセッション最終報告に記載する。

## 結論

カウンタ値と直列化済み集合を別々に保持する経路を列挙し、正常更新では食い違いを再現しなかった。一方、`SpamCache` の membership set (`spam`) と直列化済み eviction order (`spam_order`) では、部分書き込み・破損状態に対する読み込み側修復に2経路の残存不整合を実測した。

1. set/order の件数が同じでも内容が食い違うと、件数だけを見る修復判定が素通りし、order に存在しない hash が membership set に残った。
2. expiry prune が order にだけある hash を membership set へ復活させ、修復前の片側状態よりブロック方向へ誤りうる状態を作った。

両方ともシリアライズ形式は変えず、既存の「両方に存在する entry だけを正準状態とみなす」方向で修復するようにした。追加した2テストは修正前に両方とも失敗し、修正後は通過した。

## 更新経路の列挙表

静的列挙は `getInt/putInt`、`getStringSet/putStringSet`、永続化キー、`SpamCache`/tracker/store 系の公開更新関数と本番呼び出しを対象にした。「カウンタ更新」は独立 scalar counter または集合 cardinality の更新、「集合更新」は直列化済み集合・順序表の更新を意味する。

| 経路 | カウンタ更新 | 集合更新 | 実測での食い違い再現 |
|---|---:|---:|---|
| `NotificationRateLimiter.shouldNotify`: 新規通知を許可 (`nrl_window_count`, `nrl_seen_numbers`, `nrl_window_start`) | あり | あり | 正常経路では再現せず。同一 editor で count+seen+window start を書く。既存の発火・重複抑制・5件上限・窓 rollover・withheld sentinel テストが通過。 |
| `NotificationRateLimiter.shouldNotify`: 同一番号/上限到達で抑制 | なし | なし | 再現せず。状態を進めないため分裂しない。 |
| `NotificationRateLimiter.shouldNotify`: 保存済み不正状態の読み込み正規化 | あり | あり | 起点では再現しない（PR #29 で是正済み）。負 count・巨大 seen の既存テストが通過し、count は保守側・seen は dedup+cap へ正規化されることを確認した。 |
| `SilentBlockerService.handleDecision` → `recordBlock` (`count`, `week_count`) | あり | 直接の対になる集合なし | 不整合判定対象外。`count` は累積イベント数、`SpamCache` は現在の distinct 番号集合、`BlockHistoryStore` は cap/TTL 付き履歴なので cardinality が一致する契約ではない。`count` と `week_count` は同一 editor で増分される。Android service 経路は SDK-free 環境では未実測。 |
| `WeeklyDigest` → `resetWeekCounter` (`week_count`) | あり | なし | 対象外。digest 表示後に週カウンタだけを0へ戻す仕様で、対になる直列化済み集合はない。 |
| `SpamCache.add`（自動 SILENCE、ManualBlock、import 経由 ManualBlock） | membership cardinality あり | `spam_order` あり | 正常経路では再現せず。set は order から導出し、同一 editor で書く。 |
| `SpamCache.remove`（RestoreReceiver） | membership cardinality あり | `spam_order` あり | 正常経路では再現せず。set は order から導出し、同一 editor で書く。既存の orphan/cap/expiry 回帰テストが通過。 |
| `SpamCache.contains` → `pruneExpired` | membership cardinality あり | `spam_order` あり | **再現した**。order-only hash が expiry prune により set へ復活した。修正済み。 |
| `SpamCache.contains` → `pruneOverflow` | membership cardinality あり | `spam_order` あり | **再現した**。件数一致・内容不一致で修復が素通りした。修正済み。 |
| `OutboundKnown.add/addHash`（発信、CallStateObserver、RestoreReceiver） | 独立 scalar なし | `outbound` StringSet あり | 対象外。単一集合同期で、独立カウンタはない。上限・冪等の既存テストが通過。 |
| `RepeatCallerTracker.record/clear` (`repeat_caller`) | per-number 回数は同一文字列内 timestamp 列 | 同一文字列 | 対象外。回数と集合が別キーに分かれていない。既存テストが通過。 |
| `WangiriTracker.record/forget` (`wangiri_candidates`) | なし | 同一文字列 | 対象外。timestamp 付き集合だけで独立カウンタはない。既存テストが通過。 |
| `OutboundGuard.record/forget` (`outbound_guard`) | なし | 同一文字列 | 対象外。timestamp 付き集合だけで独立カウンタはない。既存テストが通過。 |
| `BlockHistoryStore.record/remove` (`block_history`) | なし | 同一文字列 | 対象外。件数は list length として一つの直列化データから導かれる。既存テストが通過。 |
| `AllowSuffixStore.allow/revoke` (`allow_suffix`) | なし | 同一文字列 | 対象外。単一の順序付き文字列だけ。既存テストが通過。 |
| `PrefixBlockStore.add/remove` (`prefix_rules`) | なし | 同一文字列 | 対象外。単一の順序付き文字列だけ。既存テストが通過。 |
| `WarningNotifier` / `PostCallAdvisor` の per-number timestamp keys | なし | 中央の直列化済み集合なし | 対象外。件数 counter を持たない timestamp key 群。 |

## 再現した不整合と修正

### 1. 件数が同じだが内容が違う set/order

再現状態: `spam_order = h0 h1`、`spam = {h1, h2}`。件数はどちらも2なので、修正前の `pruneOverflow` は一致していると判断して早期 return した。結果として order にない `h2` が membership set に残り、eviction 不能な hash が生き続けた。

修正前実測: 追加テスト `same_cardinality_set_order_mismatch_is_repaired_on_read` が失敗し、期待 `{h1}` に対して実際 `{h1,h2}` だった。

修正: `pruneOverflow` は件数一致だけでなく、order token の hash 集合と membership set の完全一致を要求するようにした。修復時は従来どおり、両方に存在し、期限切れでない、capped order 上の entry だけを正準状態へ残す。

### 2. expiry prune が order-only hash を復活させる

再現状態: `spam_order = orderOnly expiredToken`、`spam = {expiringHash}`。修正前の `pruneExpired` は order だけを見て live token から set を再構成したため、membership set に存在しなかった `orderOnly` を set へ復活させた。

修正前実測: 追加テスト `expiry_pruning_does_not_resurrect_order_only_hashes` が失敗し、期待空集合に対して order-only hash 1件が残った。

修正: expiry prune でも order token を現在の membership set と cross-reference し、両方に存在する entry だけを残すようにした。order-only entry を復活させない代わりに、修復不能な片側だけの情報は落とす。これは restore 後の番号を誤って再ブロックする方向より、着信を鳴らす方向へ倒す既存設計と一致する。

## 検証

実際に実行したものだけを記載する。

1. 起点の SDK-free test runner

   ```sh
   PATH="$HOME/tools/jdk21/bin:$PATH" GRADLE_LIB="$HOME/tools/gradle-8.14.3/lib" bash tools/run-pure-tests.sh
   ```

   変更前の起点で `OK (602 tests)` / `0 failures`。runner 内の表示文字列は `564` のままだが、実実行件数は 602 だった（既知の表示ドリフト。本レーン対象外）。

2. 再現テスト追加後・修正前

   同じコマンドで `Tests run: 604, Failures: 2`。失敗は追加した2件だけ:

   - `same_cardinality_set_order_mismatch_is_repaired_on_read`
   - `expiry_pruning_does_not_resurrect_order_only_hashes`

3. 修正後の SDK-free test runner

   同じコマンドで `OK (604 tests)` / `0 failures`。

4. 補助ゲート

   - `bash tools/check_no_network.sh app/src/main`: pass
   - `python3 tools/oracle_decision.py`: 31 cases pass
   - `git diff --check`: pass

5. full Gradle unit test の試行

   `JAVA_HOME=$HOME/tools/jdk21 ANDROID_HOME=$HOME/tools/android-sdk gradle testReleaseUnitTest --no-daemon --stacktrace` を試行したが、この VM では Gradle の single-use daemon との loopback 通信が成立せず、`Could not receive a message from the daemon` でビルド開始前に失敗した。`JAVA_OPTS` / `-Dorg.gradle.jvmargs=` でも同じ daemon 経路に倒れたため、既知の VM 制約として打ち切った。full Android-connected 実機検証は実施していない。

## 未検証・残っている事項

- `./gradlew testReleaseUnitTest` / 直接 Gradle による 42 test files の全走は、この VM の Gradle daemon 通信障害で未検証。SDK-free runner がカバーする 33 files / 604 tests は全件通過。
- Android 実機上の `SilentBlockerService` / notification / widget 結合動作は未検証。
- `tools/run-pure-tests.sh`・`RELEASING.md`・CI コメントの test count 表示と実実行件数のずれは起点時点から存在し、今回のカウンタ/集合レーンでは触らなかった。
- 保存形式は変更していない。`spam_order` の token 形式、`spam` の内容、互換読み込みの方針は維持した。

## ループへの還元

1. 分類: P-05/P-13。書き込み側が要求する不変条件（membership set と eviction order の一致）を読み込み側修復が十分に再適用していなかった型で、部分書き込みに相当する1値のずれが黙って残る P-13 系でもある。
2. 再発点検: 直前に直した `NotificationRateLimiter` の count/seen 正規化は現行に残り、負 count・巨大 seen・cap・window rollover のテストが通った。既存の `SpamCache` orphan/cap/expiry/remove 修復テストも全件通った。今回の残存は「件数だけの一致判定」と「expiry prune が cross-reference を通らない」という、前回修理の適用漏れだった。
3. 次の種: test count 表示ドリフト（runner/RELEASING/CI コメントの `564` と実測 `604`、総 `@Test` 表記のずれ）を、実装に触れず表示文字列だけ同期する小レーンに向いている。もう一つの候補は、Android 実機または Robolectric 環境で `handleDecision` の counter/history/cache 副作用順序を結合実測すること。

## 選ばなかった案と理由

- order-only hash を union して membership set に復元する案は選ばなかった。order 側が古い removal を残している場合、Restore 済み番号を誤って再ブロックするため。両方に存在する entry だけを残す intersection は着信を鳴らす安全側で、形式変更も要らない。
- test count 表示の更新は選ばなかった。既知の残候補ではあるが、このレーンの指定範囲は counter/serialized-set の実測と修正であり、表示ドリフト同期は別レーン向きの機械的作業だから。
