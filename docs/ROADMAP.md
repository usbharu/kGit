# kGit ロードマップ

各ステージは「受け入れ条件」を満たし、サブエージェントレビューとテスト通過の後にコミットする。
実装とテストはサブエージェントに委託し、オーケストレーターが設計・統合・検証を担う。

> 注記: このロードマップは各ステージ完了時点の歴史的な記録を含みます。本文中の
> Codex レビュー / Codex CLI への言及は当時の記録であり、現行の開発プロセス
> （OpenCode サブエージェントレビュー、Codex CLI 不使用。`AGENTS.md` 参照）とは
> 異なります。

## Stage 0: プロジェクト基盤

- [x] Gradle マルチモジュール (kgit-core / kgit-cli)
- [x] KMP ターゲット宣言: JVM, JS, WasmJs, macosArm64, linuxX64, mingwX64
- [x] アーキテクチャ文書とロードマップ
- [x] git リポジトリ初期化

受け入れ条件: `./gradlew projects` が成功する。

## Stage 1: オブジェクトデータベースとリポジトリ初期化

状態: 完了 (2026-11-12)。JVM 234 tests + CLI 30 tests + JS/Wasm/macOS 184 tests (当時)。
Codex レビュー 2 回（当時の記録）の指摘 (ref ロック、展開爆弾、非 UTF-8 オブジェクト、config 重複節など) を反映済み。
NIO の TOCTOU は既知の制限として後続へ延期（linked worktree は Stage 6 で対応）。

実装:
- Pure Kotlin の SHA-1、zlib (inflate / deflate)、CRC32
- `ObjectId`, `ObjectType`, `Blob`, `Tree`/`TreeEntry`, `Commit`, `Tag`, `PersonIdent`
- オブジェクトのエンコード/デコードと厳密なバリデーション
- ルーズオブジェクトの読み書き (`ObjectDatabase`, `LooseObjectDatabase`)
- `Repository.init`, リポジトリ探索、`HEAD`, loose refs, `packed-refs`, 最小 config
- CLI: `init`, `hash-object`, `cat-file`, `rev-parse`, `symbolic-ref`, `show-ref`
- 共通テスト + git CLI 相互運用テスト

受け入れ条件:
- `kgit init` したリポジトリで `git fsck --strict` がエラーなし
- kGit が書いた blob/tree/commit を `git cat-file` が正しく表示する
- git が書いたオブジェクトを kGit が読める
- SHA-1 / zlib の既知ベクタテストが通る
- `./gradlew :kgit-core:jvmTest` が通る

## Stage 2: index とコミット

状態: 完了 (2026-11-12)。JVM 389+ tests + CLI 74+ tests + JS/Wasm/macOS 329 tests (当時)。
`git status --porcelain` / `write-tree` / `commit-tree` の ID / `log --oneline` を git と比較済み。
Codex レビュー 2 回（当時の記録）の指摘 (rm 安全判定、サブディレクトリ pathspec、index 拡張分類、
skip-worktree、reflog 警告、日付形式、ワイルドカード pathspec など) を反映済み。

実装:
- dircache v2 の読み書き、拡張保持、チェックサム検証
- `FileStore` 抽象と JVM 実装、作業ツリーの走査
- `add`, `rm`, `ls-files`, `status` (short / porcelain)
- tree 構築 (`write-tree`), `commit-tree`, `commit`, `log`
- `.gitignore` の基本パターン (status/add 用)
- 共通テスト + git 相互運用テスト

受け入れ条件:
- kGit で add/commit した結果を `git status` が clean と判定する
- git で add/commit したリポジトリを kGit の status/log が正しく表示する
- index の SHA-1 チェックサムとエントリ順序が git と一致する
- 空ディレクトリを無視し、実行ビットと symlink を保持する

## Stage 3: リビジョン走査・diff・checkout・merge

状態: 完了 (2026-11-12)。JVM 528 tests + CLI 123 tests + JS/Wasm/macOS 465 tests (当時)。
revision suffix/range、unified diff、checkout/reset/branch/tag、ff/3-way merge、
conflict index stages を git と比較済み。Codex レビュー（当時の記録）の指摘 (merge abort の編集保持、
worktree transaction、ORIG_HEAD/merge state、criss-cross の明示拒否、3-dot range、
unmerged diff など) を反映済み。

実装:
- `RevWalk` (topo/date 順、first-parent)、`rev-parse` の `<rev>^`, `~n`, `A..B` 対応
- Myers diff、unified diff 出力、tree diff
- `diff`, `show`, `branch`, `checkout`, `switch`, `reset`
- 3-way merge (fast-forward 含む)、conflict marker、`merge`
- `tag` (lightweight / annotated)

受け入れ条件:
- git が作った履歴を kGit が同じ順序で log 表示する
- kGit の diff が `git diff` と一致する (テスト対象の代表ケース)
- kGit で checkout した作業ツリーを git が clean と判定する
- fast-forward / 3-way merge の結果を git が受理し、`git fsck` が通る

## Stage 4: packfile とリポジトリ最適化

状態: 完了 (2026-11-12)。pack idx v1/v2 read、非 delta pack/idx v2 write、
ofs/ref delta 解決、gc、count-objects、verify-pack、ローカル clone を実装した。
kGit が書いた pack を `git verify-pack` / `git fsck` が受理することを相互運用テストで確認している。

実装:
- pack v2 リーダ (non-delta, ofs-delta, ref-delta)。pack 間の ref-delta は共通の解決コンテキストで
  delta 深さ (既定 4095、git が生成し得る上限) と累積展開量 (既定 1 GiB) を制限し、循環も検出する。
- idx v1/v2 リーダ、idx v2 ライタ、CRC32
- 非空 pack の先頭 offset が 12 であること、空 pack が 32 byte であることの厳密な検査
- pack ライタ (非 delta)、`gc`, `count-objects`, `verify-pack` 相当
- ルーズオブジェクトと pack の透過的な読み込み
- ローカルパスからの `clone` (通常 clone は HEAD の branch のみローカル branch にし、
  全 head を `refs/remotes/origin/` に写し、tag をコピーする。bare clone は head を
  ローカル head としてコピーする)

受け入れ条件:
- `git gc` 後のリポジトリの全オブジェクトを、設定されたサイズ上限の範囲内で kGit が読める。
  既定値はオブジェクト 256 MiB、pack 読込の累積展開量 1 GiB、idx 1 GiB。上限は
  `kgit.*` 設定または `RepositoryLimits` で引き上げられる。
- kGit が書いた pack (既定の pack サイズ上限 1 GiB 以内) を `git verify-pack` と
  `git fsck` が受理する。
- kGit clone したリポジトリを git が壊れていないと判定する。clone の ref 配置は
  通常 clone / bare clone ともに git clone と比較する。
- clone が途中で失敗した場合、新規 destination は残らず、既存の空 destination は空のままである。

既知の制限:
- pack ライタは pack 全体をメモリ上で組み立て、delta を作らない。既定 1 GiB を超える
  単一 pack が必要なリポジトリは、`kgit.maxPackSizeBytes` とヒープを引き上げるか、
  Git など外部ツールで repack する必要がある。`gc` は自動分割せず、明示的なエラーで停止する。
- 既定のサイズ上限を超えるオブジェクトを含むリポジトリは、clone を含む全読み取り経路で
  失敗する。必要なら上限を引き上げる。

## Stage 5: 仕上げ

状態: 完了 (2026-11-12)。JVM 675 tests + CLI 149 tests + JS/Wasm/macOS 597 tests。
CLI コマンド実装は `kgit-cli` commonMain に移設し、JVM / JS(Node) / WasmJs(Node) /
macOS Arm64 / Linux x64 / MinGW x64 の実行ファイルを持つ。JVM 用 `kgit-cli-launcher` は
起動スクリプトのみで、コマンドロジックを持たない。
CLI の help / usage / 終了コード、README、互換性文書、相互運用スモークテストを整備。
Codex による全体レビュー（当時の記録）を 3 回実施し、公開順序のトランザクション、rollback、
gc prune、clone ownership、ref lock の解放を修正済み。

- [x] CLI のエラーメッセージと終了コードの整備
  - 全コマンドの `-h` / `--help` を stdout・終了 0 に統一
  - 不明コマンドを git 互換のメッセージと終了 1 に変更
  - 不明オプションを終了 129 にし、コマンドの usage を表示
  - usage 文字列を `Cli.kt` のコマンド表に集約
- [x] JS / Wasm / Native のコンパイル検証 (2026-11-12 時点で JS / Wasm / macOS の
  テスト 590 件が成功、Linux x64 / MinGW x64 はコンパイル成功)
- [x] API ドキュメント、README、利用例
  - [README.md](../README.md) を刷新し、[docs/COMPATIBILITY.md](COMPATIBILITY.md) を追加
- [x] 全体の Codex レビューと修正（当時の記録）
- [x] CLI の KMP 化: 共通 `CliHost`、JVM/JS/Wasm/Native ホスト、各実行ファイル、
  マルチバックエンド相互運用スモーク (`scripts/interop-smoke-multiplatform.sh`)
- [x] パフォーマンスの基礎確認 (10,000 ファイルの add / status の概算を README に記載)

受け入れ条件:
- `./gradlew build` (ホストで実行可能な範囲) が成功
- README の手順通りに動く
- 既知の制限が明記されている

## Stage 6: バグハードニング

状態: 実装継続中 (2026-12-04)。core JVM 975 tests + CLI JVM 371 tests。
`config` / `ls-tree` / `rev-list` / `cat-file --batch` を追加。
`scripts/interop-smoke.sh` と `git fsck --strict` も成功。Codex CLI レビュー（当時の記録）を
複数回実施し、指摘された pathspec の破壊的マッチ、config の生バイト保持、
reflog の既存ログ追記、ignorecase の index 綴り、FIFO rollback などを修正済み。
2026-11-27 にはシード固定の差分 fuzz (`CliDifferentialFuzzInteropTest`) を追加し、
50 seeds × 40 steps のランダム操作で git 2.56.0 と状態・reflog・出力を比較した
（reflog と exact rename の比較を有効化したキャンペーン）。
fuzz で見つかった差分として、`gc` の reflog 期限切れ、exact rename の
status/diff 表示、失敗した 3-way merge の orphan `AUTO_MERGE`、checkout /
reset / branch の reflog 追記規則を修正した。

- [x] worktree 破壊防止: `.git` パス拒否、空/末尾 `/` pathspec、basename の
  backslash 規則、submodule の `rm`、transactional `rm`
- [x] git が受理する object/config: zlib stored block、corrupt loose の pack fallback、
  空メッセージ object、`+9900` timezone、BOM/非 UTF-8 config、raw byte 保存
- [x] refs: pseudo-ref、CAS の symbolic ref、`core.logAllRefUpdates`、
  reflog revision、update-ref reflog
- [x] worktree: skip-worktree / assume-unchanged、core.autocrlf / gitattributes、
  core.ignorecase、FIFO/socket、raw symlink target、gitlink
- [x] diff/merge: xdiff change compaction、diff3/zdiff3、rename の fail-closed、
  `diff --exit-code`、`--stat`、unmerged/gitlink
- [x] pack/storage: 破損 pack の隔離、任意名 pack、delta 深さ/サイズ、
  alternates、shallow、repository format 1、tree 深さ
- [x] CLI: clone 既定名/symlink/権限/reflog、status short、log format、
  show、branch、終了コード
- [x] 差分 fuzz: ランダムなファイル変更・refs・pathspec・config・merge/reset/
  checkout を git と kGit に同じ順序で与え、HEAD/refs/index/worktree/到達可能
  object/reflog/merge state/read コマンド出力を毎 step 比較。HOME / XDG /
  `GIT_CONFIG_GLOBAL` を一時ディレクトリに隔離し、実ユーザーの git config を
  変更しない
- [x] 既知差分の解消: `gc.reflogExpire` / `gc.reflogExpireUnreachable`、
  exact rename の status/diff 表示、orphan `AUTO_MERGE`、checkout/reset/branch の
  reflog 追記規則
- [x] 未実装 CLI の追加: `status --ignored`、`reflog show/expire`、
  `merge --quit`、`clone -b/--branch`、`clone --no-checkout`
- [x] index v4 (prefix-compressed path) の読み書き
- [x] `update-ref --stdin` / `-z`（create / update / delete / verify、一括検証、
  zero new-oid の削除、HEAD reflog 連動）
- [x] detached source の clone で `init.defaultBranch` と branch 名順を git と一致
- [x] `merge --continue`（conflict 解消後と `--no-commit` 後、未解決 path の表示、
  `MERGE_MSG` の再利用）
- [x] `merge --squash`（ff / 3-way / conflict、`SQUASH_MSG` の git 互換生成、
  `commit` からの再利用、`--quit` の状態保持）
- [x] `commit <pathspec>`（worktree 内容の選択、HEAD tree を土台にした temporary
  index、未選択の staged 変更の保持、削除・ディレクトリ・glob・amend）
- [x] `remote`（一覧 / `-v` / add / remove / rename / get-url / set-url /
  prune（negative refspec・symbolic ref・source-only refspec・object id 固定の宛先・
  invalid refspec・全 symref の dangling 警告・一括削除）/
  set-head（dangling / unborn / detached・reflog）/ set-branches（mirror・
  source-only refspec）、
  tracking ref と branch config の追従）
- [x] `reflog delete`（`@{n}` 指定、dry-run、`--updateref`）
- [x] `for-each-ref`（既定形式、主要 atom、sort / count / shell / pattern）
- [x] `clean`（`-n` / `-f` / `-d` / `-x` / `-X` / `-q` / `-e`、pathspec、
  `clean.requireForce`、nested repo、subdirectory）
- [x] `describe`（annotated / lightweight tag、距離、`--long` / `--always` /
  `--match` / `--exclude` / `--all` / `--first-parent` / `--dirty`）
- [x] `log --graph`（linear / branch / 2-parent merge、`--oneline` / `--format` /
  既定形式、`-p` / `--stat` の graph prefix）
- [x] `fsck`（object / ref / reflog / index 検証、missing / broken link / dangling /
  unreachable / root、exit code bit mask）
- [x] diff / status の similarity rename（Git の chunk 類似度、`-M<n>`、
  `R<score>`、rename patch）
- [x] ローカル `push`（branch / tag の作成・更新・削除、force、`-u`、
  remote-tracking ref / reflog 更新）
- [x] `file://` / `file://localhost` transport（clone / fetch / push、
  percent-encoding）
- [x] ローカル `fetch`（既定 refspec、wildcard / 宛先 / `:dst`、
  `--prune` / `--tags` / `--no-tags` / `--force` / `--all`、FETCH_HEAD、
  remote-tracking ref / reflog / `refs/remotes/<remote>/HEAD` 更新）
- [x] linked worktree（`add` / `list` / `remove` / `prune` / `lock` /
  `unlock`、per-worktree HEAD / index / reflog、common の object / ref /
  config、bare / unborn common repo、`move` / `repair`、`list -v`、
  `prune --expire`）
- [x] per-worktree config（`extensions.worktreeConfig`、`config --worktree`、
  `config.worktree` の読み込み優先度・新規 worktree への引き継ぎ）
- [x] 非衝突 octopus merge（2 個以上の head、redundant head の縮約、
  `--no-ff` / `--no-commit` / `--squash`、複数 parent の merge commit、
  複数 head の `SQUASH_MSG`、2 head conflict state と 3 head 以上の abort）

残る制限は [COMPATIBILITY.md](COMPATIBILITY.md) に記載しています。特に
SHA-256、split index、network transport、`clone --depth` / `--single-branch`、
gitattributes の filter / merge driver、octopus の conflict state は未対応です。

受け入れ条件:
- `./gradlew clean :kgit-core:jvmTest :kgit-cli:jvmTest` が成功
- JS / WasmJs / macOS Arm64 のテストと Linux x64 / MinGW x64 のコンパイルが成功
- `scripts/interop-smoke.sh` が成功
- レビューの修正必須指摘が解消されている

## Stage 7: Mutation testing (mutflow)

状態: 完了 (2026-12-09、kgit-cli Native のみ mutflow 上流待ち)。Stage 7a で
Kotlin 2.5.0 / Gradle 9.8.1 / JUnit 6.1.3 へ更新し、Stage 7b で mutflow 1.9.0 を
opt-in (`-Pmutflow.enabled=true`) で `kgit-core` に配線した。`commonTest` を
維持するため、`runUnderTest` と `@MutationTest` の expect/actual ラッパーを使う。
JVM では util / objects / index / diff / revwalk / fs / storage / pack / worktree /
repo と root の ObjectId を mutation 対象にした。実行時間を抑えるため、CI は
`profile=pure` と `profile=services` に分けている。Linux / MinGW x64 Native は
`profile=native` で index / revwalk のみ動作を確認済み。mutflow 1.9.0 の
Kotlin/Native バックエンドは util / objects / diff の Char・mixed numeric 演算の
変異で内部エラーになるため、これらは Native の対象外としている。2026-12-09 の
GitHub Actions では全 mutation ジョブと閾値ゲートが成功した。

- [x] Stage 7a: ツールチェーン更新 (Kotlin 2.5.0 / Gradle 9.8.1 / JUnit 6.1.3)
- [x] Stage 7b: mutflow 1.9.0 の opt-in KMP 配線 (JVM / linuxX64 / mingwX64)
- [x] `commonTest` 用の `runUnderTest` / `@MutationTest` ラッパー
- [x] Crc32Test / Sha1Test のパイロット
- [x] core util 全体への拡大
- [x] core objects 全体への拡大
- [x] index / diff / revwalk への拡大
- [x] worktree / pack / repo / fs / storage への拡大 (survivor triage は継続)
- [x] kgit-cli JVM への配線とベースライン (survivor triage は継続)
- [ ] kgit-cli Native への拡大 (blocked: mutflow 1.9.0 Kotlin/Native backend の Char/Int エラー)
- [x] Linux x64 Native weekly CI (2026-12-09 初回 GitHub Actions 実行成功)
- [x] MinGW x64 Native の実験的 CI 検証 (2026-12-09 `windows-latest` で成功、`continue-on-error` は継続)
- [x] mutation score のベースライン記録とパッケージ閾値
- [x] survivor の初期 triage ([MUTATION_TRIAGE.md](MUTATION_TRIAGE.md))

受け入れ条件:
- `-Pmutflow.enabled` なしの通常ビルドと全ターゲットのテストが成功する
- `./gradlew :kgit-core:mutflowJvmTest -Pmutflow.enabled=true` が mutation を discover する
- Linux x64 の mutation task が CI で実行できる
- MinGW x64 は experimental CI で検証を継続する
- survivor の分類と等価変異の抑制理由が [MUTATION_TESTING.md](MUTATION_TESTING.md) に記録されている
- レビューの修正必須指摘が解消されている
