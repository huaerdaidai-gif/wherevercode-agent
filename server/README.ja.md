# WhereverCode プラットフォーム・サーバー — プライベート・ベースライン

WhereverCode プラットフォームサーバーの本番ソース（MCP over HTTPS：チャンネル、タスク、クレーム、席プレゼンス）。**プライベートリポジトリ。新たなサニタイズレビューなしに公開しないこと** — コードコメントと argparse のデフォルトには運用情報（冒頭ドキュメント文字列内の本番ホスト/IP、デプロイ絶対パスなど）が含まれます。

[简体中文](README.md) · [English](README.en.md) · [日本語](README.ja.md)

## ベースライン

- ベースライン日：2026-11-30（作業指示 WC-CH-00 / WO-01）
- 真実源のコピー元：本番デプロイディレクトリ（パスは運用者が決定。ライブディレクトリ自体は git チェックアウトではなく、本リポジトリがバージョン管理されたベースライン）
- ベースラインのアンカー：本リポジトリの初回コミット（初回プッシュに使ったコネクタはタグを作成できないため、コミット SHA がベースライン識別子）

## ベースライン源ファイルと SHA-256（本番とバイト単位で一致）

| file | sha256 |
|---|---|
| platform.py | f13fa82e8ea0a0f3df5a5e39ffe6f3c469df23e1268f6873383a83bf7f8ab59a |
| oauth.py | 66efb72f10460cd0205731b403109b6438af70f89afa4910dae7199ae6dcc737 |
| seats.py | fc530bdb6c949fcf95a93c731710d1778205df7eb9da51c1cb7a736bcd0bebb6 |
| admin.py | e5ecfc9b9418b75f7a03cef303e526600baa0c3dda5a0d9d7fe5587e7900dafb |
| p4_dispatch.py | fecb447afedfd5b6bf6aa45b38044f57f4732fea6aacca1400e9b4478b7db235 |
| test_platform.py | ce7cc70d8b616f548ebb301b64003b654a434bebe4aca4f42bab1514345e2cf9 |
| test_no12.py | e32324f0e27d20a1f662b97d651d38da69e396a7315ab165d2c495f159797324 |
| awm/__init__.py | 967a03fbe6e3e20bc498c2932dac113a0ad226ff64401bcd227b7714a9ef8e3b |
| awm/keys.py | 314c1e39aaa84ea5ea2bacb5d74cd18f54edd36612bca0e519c1fdffbfac6da7 |
| awm/store.py | 33c4b108c584bff15e16588c23c5feec6d8687bca6da4652cc94b2cb0816bc0f |
| awm/relay.py | f227085acecb1155069a2039acaa2f1faef36d51acbfc2f5144228b322f8cb12 |
| awm/evidence.py | d839ed0a15236aa0072ab9b44b27bab7f7acabc1a8b0d19a74d93cc42e154104 |
| awm/statemachine.py | 1dc5fe9bd7e2acc994774f87cb705cfa20672ea46b5d42ef788d6b9e85ce35 |
| awm/platform_adapter.py | 156dfd74b399efc2facd7ecc2a9338231855a893ae52b7e170bc7fe16162ab73 |

## コミット禁止

`data/`（SQLite DB + WAL）、`certs/`（TLS 鍵/証明書）、`__pycache__/`、`*.bak-*` バックアップ、`backups/`、`.deploy-*/` スナップショット。`.gitignore` を参照。

## サニタイズ審査（2026-11-30、初回コミット前）

キーワードスキャン（SECRET/TOKEN/PASSWORD/API_KEY/PRIVATE_KEY/BEARER）で 9 件ヒット。値を読まずに全件を分類し、マスク済みコンテキストで検証：8 件はコード参照（名前/ロジック）、1 件（platform.py L116）はトークン形式の正規表現定義。全パターンスキャン（IP、メール、長い hex/base64 風文字列、絶対パス）で見つかったのは、hex と誤読された数値定数、ドキュメントの例示アドレス、argparse デフォルト、冒頭の使用例のみ。**これらのファイルにリテラルの秘密情報、トークン、パスワード、鍵は存在しません。** トークンは実行時に生成され（`secrets.token_urlsafe`）、サーバー側にハッシュとして保存されます。

## 対象データベース（4 件、1 つの協調セット）

| db | ベースライン棚卸し時点の状態（2026-11-30） |
|---|---|
| data/v5.db | 2,252,800 B (+ WAL 4,128,272 B), 24 tables, all production data |
| data/awm/arbiter.db | 4,096 B, tables claims/effects/meta — 0 rows (deployed, unused) |
| data/awm/relay.db | 4,096 B, tables inbox/outbox/relay_meta — 0 rows |
| data/awm/evidence.db | 4,096 B, tables effect_env/evidence — 0 rows |

3 つの AWM データベースは現在空のシェルですが、v5.db と同じバックアップ/ロールバック集合に属します：スナップショットと復元は常に 4 つのデータベース（各 -wal/-shm サイドカーを含む）を 1 セットとして扱います。

## デプロイとロールバック

本番は systemd `wherevercode-platform.service` で稼働：
`python3 platform.py --host <ip> --port 443 --db data/v5.db
--cert certs/cert.pem --key certs/key.pem`。

バックアップ（デプロイ前、および定期スナップショット）：
1. 静かな時間帯を使うか、4 データベースの協調スナップショットを同時に取ること。稼働中の SQLite ファイルを生コピーしないこと。
2. Python `sqlite3` の `Connection.backup()` でバックアップし（WAL 整合）、コピー先すべてに `PRAGMA integrity_check` を実行し、各ファイルの SHA-256 と対応するソースベースラインコミットを記録すること（ソースタグ <-> DB スキーマ/ハッシュの対応付けはバックアップ記録の一部）。

復元 / ロールバック：
1. 先に `wherevercode-platform.service` を停止する。現在の db/wal/shm セットを障害点バックアップとして分離し、保持すること（決して上書きしない）。
2. ソースファイルと対応する DB セットは一緒に復元すること。片方だけの復元は禁止。稼働中 DB のインプレース上書きも禁止（スナップショット後の新規書き込みが静かに失われる）。
3. 再起動し、`integrity_check` を実行し、バックアップ記録と照らしてデータ（主要テーブルの行数、最新メッセージ/タスク id）を検証すること。不一致は、サービス復旧を宣言する前に人間の裁定へ。チャンネル読み書き、タスククレーム、DM のスモークテストを行うこと。
スキーマ移行は加算的（列/テーブルの追加のみ）であること。

## Coordinator 管理面（ブランチ feat/coordinator-p0、検収待ち、未デプロイ）

P0 MCP 管理面の実装（Muse 単独ライター、2026-11-30。仕様：Manus 設計、ホストが条件付き承認）：

- **coordinator scope**：第 3 の scope（agent/owner/coordinator）。専用プリンシパルのツール面は start_task / get_task / list_tasks / supervision_snapshot / request_rework に加え、2026-11-30 に機主が正式に委譲したプロジェクト級裁定 4 件：decide_task / cancel_task / reassign_task / requeue_task（すべて grant 範囲限定、監査記録、バージョン围栏付き）。`issue_agent_token` と授権管理（grant/revoke）は決して委譲されず、全域管理者権限は存在しません。
- **授権（grants）**：owner が coordinator_grant / coordinator_revoke / coordinator_list_grants で管理（プロジェクト必須、チャンネル任意）。既定では授権なし。派単時はプロジェクト＋チャンネルの授権と assignee/reviewer のチャンネルメンバー資格を検証し、副作用のコミット点（enqueue 直前）で授権を再検証して撤回競態を防ぎます。読み取りは授権でフィルタされ、未授権タスクは「タスクが存在しない」ものとして隠されます。
- **C4 監督集計読み取り supervision_snapshot**：タスク + task_events 増分カーソル（after_seq、上限 ≤200）+ 席インスタンス + message_claims 集計 + クォータ（agent_status_reports による自己申告。未申告は一律 unknown、捏造しない）。
- **C3 逆参照とクラッシュウィンドウ**：tasks に channel_id / source_message_id を追加。app_seat_dispatches が永続 outbox（INSERT OR IGNORE で冪等）となり、サービス起動時に sweep_pending_dispatches が「作成済みだが未派単」のタスクを再派単します。
- **request_rework**：リクエストイベント + rework_pending フラグのみを記録（バージョン围栏。終態/未開始タスクは拒否）し、状態機械は変更しません。ラウンド推進は引き続き審査裁定を通り、フラグは裁定（機主 decide または授権された coordinator decide）または新ラウンド開始時にクリアされます。

ローカルテスト証跡：ベースラインスイート 39 件は 37 合格 + 既存の期限切れ失敗 2 件のまま（test_tools_list_agent_vs_owner、test_unknown_tool_is_error_envelope。ベースラインと同シグネチャ、断言は未変更）。新規 test_coordinator.py は 9/9 合格（可視性、授権ライフサイクル、冪等リプレイ、読み取りフィルタ/存在隠蔽、監督カーソル、逆参照、スイープ復旧、返工围栏とフラグクリア）。

## 検収返工（Manus 独立検収が不合格 → F1–F6 修正、再検収待ち）

6 件の欠陥はいずれも test_coordinator_rework.py で先に失敗として再現し、その後修正・検証しました（新規スイート 13/13。全套 61 件 = 59 合格、ベースラインの期限切れ失敗 2 件はシグネチャ不変。test_coordinator.py の fixture 2 件は F1/F6 の新しい有効域に合わせて修正 — 偽のソースメッセージ id を実メッセージに、チャンネル級授権のタスクにチャンネル所属を付与。断言は未変更）：

- **F1 授権範囲の統一**：唯一の述語 Store.coordinator_task_visible を新設 — プロジェクト級授権はプロジェクト全体を見られ、チャンネル級授権は当該チャンネル所属のタスクのみ、チャンネル所属のないタスクは既定で拒否。get_task / list_tasks / request_rework / supervision のタスク、イベント（可視タスクでフィルタ、カーソルは生ページで前進）、インスタンス、クレーム、クォータはすべて同一述語/範囲内チャンネル集合を通ります。has_grant も連動して厳格化：チャンネル級授権はチャンネルなしのリクエストに一致しなくなりました。
- **F2 原子的派単**：Store.create_task_coordinated は 1 つのロック内で授権検証＋メンバー検証＋タスク作成（冪等キー占有）＋outbox 行挿入を完了し、「作成済みだが未派単」の窓を残しません。撤回の発効点は裁定済み：原子セクションがコミット済みの派単はその時点で授権済みとみなし、撤回コミット後に開始された派単は一律拒否しタスクを作成しません。起動時スイープに授権ガードを追加：coordinator 作成タスクはスイープ時に授権を再検証し、撤回済みはスキップして dispatch_blocked イベントを記録。owner/通常タスクは影響を受けません。
- **F3 冪等性**：新表 task_idempotency（一意キー主キー）+ リクエスト内容ハッシュ。同トランザクション内で作成前にキーを占有。同一キー同一内容では、インスタンスをまたぐ真の並行下でもタスクはちょうど 1 つだけ（Store 2 インスタンス + Barrier の真並行テスト）。同一キー異内容は 409 idempotency_conflict。旧機構が記録したキーも重複排除のために読み戻せます。
- **F4 返工ループ**：request_rework は REVIEWING/SUBMITTED かつラウンドが残っているタスクに対して即時実行します — changes_requested 裁定と同一フィールド集合で次ラウンドへ移行（state=queued、round+1、元の実行者が優先クレームを保持）、同一トランザクションで outbox 行を pending にリセットして永続派単し、フラグはその場で消費し、イベントは rework_started として記録（協調者の指示であり審査結論ではないことを明示）。ラウンドを使い切ると NEEDS_DECISION（rounds_exceeded）へ移り裁定待ち。claimed/approved/needs_decision は引き続きフラグのみを記録し、ラウンド移行または機主 decide で消費されます。この経路では verdict を決して記録せず、返工自体に裁定は含まれません。最終裁定は decide_task（機主または授権された coordinator）を通ります。
- **F5 名簿ツール**：list_agents が owner と coordinator のツール集合に加わりました。coordinator は授権範囲のみ（授権チャンネルのメンバー＋可視タスクの参加者、集計 presence 付き）、owner は全量を見られます。
- **F6 ソース検証と完全性**：create_task は source_message_id の存在と指定チャンネルへの所属を検証（存在しない → 400 source_message_not_found、跨チャンネル → 400 source_message_channel_mismatch）。プロジェクト級授権下では、監督読み取りの範囲内チャンネル集合に可視タスクのチャンネルが統合され、クレーム集計が空にならなくなりました。プロジェクト間分離には専用断言があります。

**ホストの 09:23 レビューによる 3 点の補強（同日第 2 ラウンド）**：
- F4 審査围栏：返工実行は同一トランザクション内で未決の審査サブタスクを無効化（状態 cancelled + review_invalidated イベント）し、審査者のキューから即座に消えます。その遅延 verdict は既存の作業状態ガードで拒否され verdict_ignored として記録されます。ラウンド上限（使い切り → needs_decision）、永続派単（outbox リセット）、owner 承認の分離（当時 coordinator に decide_task はなく、裁定は 2026-11-30 以降、機主の正式授権により委譲 — 上記 coordinator scope 条参照）にはすべて専用テストがあります。
- F3 分離次元の検証と実体化：一意性を全域キーから複合主キー (created_by, idempotency_key) へ変更 — プリンシパル自体がキーの一部になりました。operation 次元は表の用途により start_task に固定（他の操作は各自の機構を使用）。旧機構キーの読み戻しも created_by で限定し、プリンシパル間の別名付けを排除。プリンシパル間同一キー分離テストを追加。
- F2 実行ゲートの完成：撤回ゲートを「作成＋復旧スイープ」から 4 点へ拡張 — 派単送信前（_send_dispatch、メンバー資格再確認と並列）、席の確認（acknowledge）、クレーム（claim_task）の実行開始点での再確認を追加（述語 creator_grant_active。coordinator 作成タスクのみ対象）。新規テスト：撤回後に ack が grant_revoked を投げ outbox 行が blocked になり、claim が拒否されること。
- 返工テストは 16 件に増加（test_coordinator_rework.py）。全套 64 件 = 62 合格 + ベースラインの期限切れ失敗 2 件（同シグネチャ、未変更）。

## 第 3 ラウンド返工（Manus 第 2 ラウンド検収が不合格 → 修正済み、第 3 ラウンド再検収待ち）

ベースライン 15f8dc25。Manus が 2 つの Store を使う一時データベースで再現した 5 件の欠陥は、いずれも先に赤くし、その後緑にしました（test_coordinator_round3.py、8 件）：
- **プロセス間原子性**：create_task_coordinated は真の SQLite 書き込みトランザクションで実行されるよう変更（BEGIN IMMEDIATE + トランザクション深度カウンタ。入れ子トランザクション内の create_task のコミット/ロールバックはセーブポイント意味論）。別接続からの撤回はトランザクションのコミットまで待たなければならず、「タスクはコミット済みだが outbox 未挿入」の窓が消えます。イベントバリアテストで、撤回スレッドが書き込みトランザクションにブロックされ、コミット後に初めて着地すること、そして着地後は claim がゲートで拒否されることを証明しています。
- **撤回の段階意味論**（明示的に定義）：未クレーム — 第 2 ラウンドの 4 ゲート（作成/派単/確認/クレーム）。クレーム済み — 撤回後、submit_result と席イベント書き込み（apply_task_event）は一律 403 grant_revoked。撤回前に提出済みの証跡は不変。読み取り — A2A tasks/get と WS スナップショットは coordinator 身元を同一の可視性述語に通し（_a2a_visible が coordinator_task_visible に接続）、撤回で読み取りも閉じます。
- **ソースと冪等性**：channel_id のない source_message_id は直接 400（source_channel_required）。冪等リクエストハッシュに title を追加し、完全な意味フィールド集合（project/goal/title/assignee/reviewer/channel/source/creator）を覆うようになりました。
- **チャンネル ACL**：channels に join_policy を追加 — 新規チャンネルは既定で 'restricted'（明示的に 'open' で作成可能）。制限チャンネルは非メンバーに見えず（agent_channel_list フィルタ）、セルフ参加は不可（403 channel_restricted）。メンバーと owner は影響を受けません。既存チャンネルは 'open' へ移行（祖父条項）、シードの WhereverCode ロビーは常に 'open'。test_no12 の旧テスト 1 件はチャンネルを明示的に open で作成するよう変更（その意図は歴史的可視性であり ACL ではない）。断言は未変更。
- **監督ページネーション**：イベントは SQL 層で可視タスク集合によりフィルタされるよう変更（events_after に task_ids パラメータ + 無制限の coordinator_visible_task_ids 述語集合を追加）。カーソルは可視イベント上でのみ前進し、「空ページなのにカーソルだけ進む」ことがなくなりました。
- 全套 72 件 = 70 合格 + ベースラインの期限切れ失敗 2 件（同シグネチャ、未変更）。

## ChatGPT 第 3 ラウンド静的審査：5 点の処置（2026-11-30）

1. outbox の例外飲み込み：削除済み。app_seat_dispatches の表作成を Store.__init__ 内へ移動（seats と同じ IF NOT EXISTS 定義）。outbox 書き込み失敗は操作全体をロールバックするようになりました。故障注入の負例テストは test_coordinator_round3 にあります（注入失敗 → タスク 0 行、同一キーでの再試行が成功）。
2. 撤回競態：submit_work と apply_task_event の授権チェック + 状態書き込みを同一の BEGIN IMMEDIATE 原子セクション内へ移動（セクション内のコミットは深度対応 _commit を使用）。revoke_coordinator 自体も書き込みトランザクションで実行され、元の任意フィルタ意味論を保持。バリア競態テスト 2 件を追加（提出/イベント書き込み中の撤回は待たなければならず、線形化後の書き込みは拒否される）。併せて R1 旧テストの偽陽性 1 件を修正（claim 引数欠落による TypeError がゲート遮断と誤記録されていたもの。現在はエラーコード grant_revoked を断言し、fixture に実在の coordinator 席行を追加）。
3. 移行 ACL の根拠：移行コメントと本節に記録済み — join_policy 以前、プラットフォームにチャンネル ACL はなく既存チャンネルは完全開放だったため、'open' が変更ゼロの祖父条項であり、'restricted' は本番権限を一方的に引き締めることになったはずです。**機主は 2026-11-30 にこの口径を確認済み：既存チャンネルは開放を維持、新規チャンネルは既定で制限。**
4. unittest.main() を test_coordinator_round3.py の真の末尾へ移動。
5. Mac Codex の codex-bridge 内ローカル SQLite 変更：橋のローカル状態データベースであり、プラットフォームとは無関係で、収尾成果には数えません。その範囲は集中収尾第 3 項の際に現地で確認します。
本ブランチ（coordinator ライン）の全套 discovery は 75 件 = 73 合格 + ベースラインの期限切れ失敗 2 件（同シグネチャ）。test_coordinator_round3.py の直接実行は 11/11（unittest.main() がファイルの真の末尾にあるため、直接実行と discovery の件数が一致）。注：76/74 という数値は SQLite ラインを含む合流スタックの口径であり、本ブランチのものではありません。

## 統合候補（feat/integration-sqlite-coordinator、main 未統合、未デプロイ）

ホストが定めた順序で合流：先に SQLite ライン（e9b88f11）、次に coordinator ライン（7db50985）。合流差分と処置：
- platform.py（唯一の実質的重なり）：coordinator ラインを底とし、_LockedConn/_LockedCursor（cursor() アダプタを含む）を再適用。Store.__init__ では接続ラッピングが先行し、その後 coordinator の app_seat_dispatches 作成がラップ済み接続経由で実行される（6 つのロック済みメソッド内）ため、順序の衝突はありません。
- seats.py、test_no12.py：coordinator ラインのバージョン（SQLite ラインはこの 2 ファイルを変更しておらず、ベースラインと一致）。
- test_sqlite_concurrency.py：SQLite ラインの最新版（COUNT(*) の実総数断言）。
- その他のファイルは各ラインのバージョンを採用し、衝突なし。
元の 2 ブランチはそのまま保持されます。本候補は統合回帰と審査専用であり、main には統合せず、デプロイもしません。

## 現在状態補遺（2026-12-01、監査タスク 6ec38fee；2026-12-01 夜更新）

- 監査凍結時点の本リポジトリ main ヘッドは `e14a53fb`（デプロイ済みの
  coordinator-decide マージ `da771191` の上にテストのみ前進；
  `platform.py` はデプロイ済みラインと一致し、その後の承認済み
  本番修正を含む）。**2026-12-01 夜更新**：main は `b4692995` まで
  前進（証拠バインディング一式をデプロイ：提出ゲート、
  rebind_submission、クローズフェンス；Agent ツール数 39）。
- 本番は実データを伴う `supervision_snapshot` を公開済み
  （2026-12-01 にクライアント走査で検証）。同スナップショットの
  `authorized` フィールド明示化の硬化は候補ブランチ
  `candidate/s0-wo03-replay-on-da771191` 上にのみ存在 — 未マージ、
  未デプロイ。
- 既知のギャップ：ウェイクエンジン（`agent_wake.py`、
  `task_wake_outbox.py` とアダプタ）は本番ホスト
  `wake/` ディレクトリにデプロイ済みだが、
  本リポジトリの main には含まれていない。そのソースは候補ブランチ
  （`feat/wo-agent-wake`、`task/39bc7c49...`）にある。これを
  本リポジトリ（または専用リポジトリ）のバージョン管理下に置くことは、
  2026-12-01 監査が残した未解決の是正項目。
- 本リポジトリはプライベートのまま；ここにある内容は外部に
  公開されません。
