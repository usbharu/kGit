# kGit 互換性

最終更新: 2026-12-30

検証環境: macOS (darwin), git 2.56.1, Gradle 9.8.1, Kotlin 2.5.0, JUnit 6.1.3
状態の意味: **対応** = 実装済みで git と比較済み、**部分対応** = 主要ケースのみ、または制限付き、
**未対応** = 実装していない

この文書は「どこまで git と互換か」を正直に示すためのものです。網羅的な仕様適合の
主張ではなく、実際にテストした範囲と既知の差分を記録します。2026-11-12 のバグ
ハードニングで、破壊的パス・pathspec、git が受理するオブジェクト/config、pack、
diff/merge、sparse checkout、改行変換、大文字小文字、shallow、alternates などの
互換性を追加しました。

## CLI ホストとプラットフォーム

| ホスト | 状態 | 検証内容 | 既知の制限 |
| --- | --- | --- | --- |
| JVM (`JvmCliHost`) | 対応 | `jvmTest` と `scripts/interop-smoke.sh` | symlink 検査は検査と操作が別で TOCTOU の窓が残る（`openat(2)` / `O_NOFOLLOW` 相当なし） |
| JS / Node.js (`JsCliHost`) | 対応 | `jsTest`、生成 JS 実行ファイルで init → add → commit → log → status、`git fsck --strict` | symlink は Windows の権限に依存。実行ビットは Windows では false / no-op。raw 非 UTF-8 symlink target は Okio の String 制約により保持できない。POSIX の symlink target は raw の `readlink` / `symlink` で表記をそのまま往復する |
| macOS Arm64 (`NativeCliHost`) | 対応 | `macosArm64Test`、生成 `.kexe` で同フロー、`git fsck --strict` | Okio のメタデータ制限。symlink 検査は JVM と同じ TOCTOU の窓が残る。raw 非 UTF-8 symlink target は Okio の制約 |
| Linux x64 (`NativeCliHost`) | 対応 | `linuxX64Test`（CI の ubuntu-latest）、`compileKotlinLinuxX64` / `linkDebugExecutableLinuxX64` | macOS 開発機ではクロスコンパイルのみ。実行テストは CI の ubuntu-latest で `:kgit-core:linuxX64Test :kgit-cli:linuxX64Test` を実行する |
| MinGW x64 (`NativeCliHost`) | 対応 | `mingwX64Test`（CI の windows-latest）、`compileKotlinMingwX64` / `linkDebugExecutableMingwX64` | 実行ビットなし、symlink は権限依存。標準入出力は `_setmode(..., _O_BINARY)` でバイナリモードに切り替える。実行テストは CI の windows-latest で `:kgit-core:mingwX64Test :kgit-cli:mingwX64Test` を実行する |
| WasmJs (Node.js) (`WasmCliHost`) | 対応 | `wasmJsTest`、生成 Wasm 実行ファイルで init → add → commit → log → status / diff、`git fsck --strict` | Node.js 専用で Node.js 24 以降が必須（`process.getBuiltinModule` を使用）。実行ビットは Node の `chmod`、symlink は Node の `symlink` に依存。Windows では実行ビット無効・symlink は権限依存 |

JS / Native / Wasm の CLI コマンドロジックは JVM と同じ commonMain を共有する。差分は
`CliHost` 実装だけで、コマンドの出力・終了コード・Git 形式の読み書きは共通である。
`OkioFileStore` は `FileStorePaths` のパス検証、`FileTooLargeException`、
`NoSuchFileException` への変換を JVM 実装と共有する。`WasmNodeFileStore` も同じ
パス規則と例外を使い、Node `fs` の `lstat` / `readRange` / `rename` / `chmod` /
`symlink` を直接呼ぶ。JVM の `NioFileStore` と Wasm は raw bytes の symlink target を
保持でき、POSIX の Okio は raw の `readlink` / `symlink` で `dir/` などの表記を保持する。

すべての `CliHost` は `readHostFile`、`homeDirectory`、`xdgConfigHome`、
`systemConfigPath`、`isWindows` を提供し、`attachHostConfiguration` が
`Repository.externalFileReader`、`homeDirectory`、`xdgConfigHome`、`isWindows` と
`GitConfig.xdgConfigHome` を設定する。そのため JVM に限らず JS / Native / Wasm でも
system / global config の `include.path` / `includeIf` と、絶対パスの
`core.excludesFile` や XDG 配下の ignore file を解決する。非 JVM ホストのパスは
`FileStorePaths` で絶対パス・NUL・`..` を拒否し、Windows の leading `\`、
UNC（`\\server\share`）と drive-relative（`C:` / `C:foo`）も拒否する。POSIX の
バックスラッシュは通常のファイル名文字として扱い、Okio では `\` を含むパスを
raw platform 呼び出しへルートしてディレクトリ区切りに誤解釈しない。Windows の
UNC server/share root は `HostPath` / linked worktree / alternates / Okio 解決で
維持する。

## CLI コマンド

| コマンド | 状態 | git 2.56.1 で検証 | 備考 |
| --- | --- | --- | --- |
| `init` | 対応 | はい | `git fsck --strict` が受理。`--bare` / `--initial-branch`、`init.defaultBranch`、reinit 判定。`init.defaultBranch` 未設定時の既定ブランチは git と異なり **意図的に `main`**（kGit の仕様）。macOS / Windows では `core.ignorecase`、macOS では `core.precomposeunicode` を書く |
| `hash-object` | 対応 | はい | `-t` / `-w` / `--stdin` / `--stdin-paths` / `--literally` / `--path` / `--no-filters` / `--filters`。clean filter と `core.autocrlf` を適用し、git と同じ ID。`filter` / `working-tree-encoding` は fail-closed |
| `cat-file` | 対応 | はい | `-t` / `-s` / `-p` / `-e` / `<type> <object>` / `--batch` / `--batch-check` / `--batch-all-objects` / `--batch-command` / `-Z`。tree の表示形式も比較 |
| `rev-list` | 対応 | はい | `--count` / `--all` / `--branches` / `--tags` / `--remotes` / `--parents` / `--objects` / `--objects-edge` / `--boundary` / `--reverse` / `--topo-order` / `--date-order` / `--author-date-order` / `--first-parent` / `--no-merges` / `--merges` / `-n` / `--max-count` / range / `^A` / `^@` / `^!` / `--not` / `--abbrev-commit` / `--no-abbrev-commit`。`-n -1` / `--max-count -1` は無制限。`--objects` は lightweight tag の tree/blob と annotated tag の peeled 非 commit object も git と同じ順序で列挙する。rev 名と既存 path 名が衝突する引数は `--` なしでは拒否して exit 128、`--` 以降は pathspec として扱う |
| `ls-tree` | 対応 | はい | `-r` / `-t` / `-d` / `-l` / `-z` / `--name-only` / `--name-status` / `--object-only` / `--full-tree` / `--abbrev` / `--format` / path / subdir / tag・tree・commit |
| `config` | 対応 | はい | get / set / `--get` / `--get-all` / `--get-regexp` / `--add` / `--unset` / `--unset-all` / `--list` / `--local` / `--worktree` / `--global` / `--system` / `--file` / `--bool` / `--int` / `--path` / `--rename-section` / `--remove-section` / `--show-origin` / `--show-scope` / `-z` と subcommand 形式（`config get` / `set` / `unset` / `list` / `rename-section` / `remove-section` 等）。`include.path` / `includeIf` は読み取り時にファイル位置で inline 展開し、repository config のほか system / global config の include も JVM / JS / Native / Wasm で解決する。`GIT_CONFIG_GLOBAL`、`XDG_CONFIG_HOME`、`GIT_CONFIG_SYSTEM` を尊重し、`GIT_CONFIG_NOSYSTEM` は明示 system ファイル指定より優先して system layer を無効化する（明示 `--system` 読み取りのみ例外）。`--worktree` は `extensions.worktreeConfig` 有効時に per-worktree の `config.worktree` を読み書きし、linked worktree が無い場合は local にフォールバック。worktree 値は common config より優先 |
| `rev-parse` | 対応 | はい | `^` / `~n` / `^{}` / `^{commit}` / `^{tree}` / `^{blob}` / range、`HEAD@{n}` / `@{u}`、`--verify` / `-q` / `--quiet` / `--short[=<n>]` / `--abbrev-ref` / `--show-toplevel` / `--is-inside-work-tree` / `--show-prefix` / `--show-cdup` / `--is-inside-git-dir` / `--is-bare-repository` / `--is-shallow-repository` / `--git-common-dir` / `--absolute-git-dir`。無引数は何も出力せず exit 0。`--short` と `--verify` は stdout 出力前に単一 revision を検証し、range や複数 revision は stdout を空のまま exit 128（`Needed a single revision`）にする。未対応の主なオプション（`--symbolic` など）と index の `:path` / `^{/regex}` は「既知の差分・制限」を参照 |
| `update-ref` | 対応 | はい | expected-old 付き更新、`--no-deref`、削除、`-m` / `-m<reason>`、`--` 終端、reflog 追記。`--stdin` / `-z` の update / create / delete / verify / option / start / prepare / commit / abort に対応し、入力全体を 1 トランザクションとして検証してから適用する。`start` したトランザクションは `commit` まで適用されず、未 commit のまま EOF に到達すると破棄する。`prepare` は検証のみ、`commit` で再検証して適用、`abort` で破棄する。zero new-oid は削除。削除時は reflog も削除。存在しない object と branch への非 commit 書き込みを拒否 |
| `symbolic-ref` | 対応 | はい | 読み書き、`--short`、`-d`。`HEAD` の削除は拒否 |
| `show-ref` | 対応 | はい | `--head` / `--heads` / `--tags` / `--branches` / `--verify` / `--hash` / `--exists` / `-d`。pattern は git の exact / `/` suffix 規則 |
| `clean` | 部分対応 | はい | `-n` / `-f` / `-d` / `-x` / `-X` / `-q` / `-e`、pathspec、`clean.requireForce`、nested repository の `-ff`、subdirectory からの実行。`-i` interactive と `-e` の高度な negation は未対応 |
| `describe` | 部分対応 | はい | annotated tag（`--tags` で lightweight も）、`--long` / `--always` / `--abbrev` / `--match` / `--exclude` / `--all` / `--first-parent` / `--exact-match` / `--dirty`。`--candidates` の探索打ち切りと `--contains` は未対応 |
| `for-each-ref` | 部分対応 | はい | 既定形式、`--format`（`refname` / `objectname` / `objecttype` / `objectsize` / `subject` / `body` / `contents` / author・committer・tagger の name/email/date / `creatordate` / `creator` / `HEAD` / `symref`、`:short`）、`--sort`（refname / objectname / objecttype / objectsize / 各 date）、`--count`、`--shell`、`--omit-empty`、pathname wildcard pattern、`--merged` / `--no-merged` / `--contains` / `--no-contains` / `--points-at`。`align` / `if` / `color` atom、`version:refname`、`--python` / `--perl` / `--tcl` は未対応 |
| `add` | 対応 | はい | 実行ビット、symlink、`.gitignore`、pathspec、`-A` / `--all` / `-u` / `--update` / `-f` / `--force` / `-N` / `--intent-to-add`。空 pathspec・末尾 `/` の誤マッチを拒否し、pathspec なしでは exit 0 のまま stdout を空にして stderr に `Nothing specified, nothing added.` と kGit のヒント（`advice.addEmptyPathspec` で抑止可能）を出す。FIFO/socket は無視、tracked FIFO への add は拒否。明示 pathspec が ignored directory を指す場合は、同じ pathspec で selected された tracked file を index に反映したうえで exit 1 と git 形式の警告を出す。`-N` は空 blob と intent-to-add flag で index に登録し、commit には含めない。skip-worktree 対象を明示 pathspec で指定した場合は index を変更せず警告と exit 1 で拒否する |
| `rm` | 対応 | はい | `--cached`、`-r`、`-f`、安全判定を git と比較。worktree 削除に失敗した場合は index を変更しない |
| `ls-files` | 対応 | はい | `--stage` / `-o` / `-d` / `-m` / `-z` / `--exclude-standard` |
| `write-tree` | 対応 | はい | tree ID が git と一致 |
| `commit-tree` | 対応 | はい | tree / parent / message から同一の commit ID |
| `commit` | 対応 | はい | `-a` / `--allow-empty` / `--amend` / `--no-edit` / `-q` / `-m` / `-F` / `--author` / `--reset-author`。`-m` と `-F` の併用は拒否。グローバル config と `EMAIL` fallback。`--amend` で空になる場合は `--allow-empty` なしで拒否。`--reset-author` は `--amend` と併用で author の識別子と時刻を現在の値に置き換え、`--amend` なしや `--author` との併用は exit 128 で拒否する。`-a` は失敗時に index を byte 単位で変更しない。pathspec 付き commit は HEAD tree を土台に worktree の内容を選び、未選択の staged 変更を保持する。`-a` との併用・merge 中の partial commit は拒否。成功時は branch 行に続けて diffstat と `create mode` / `delete mode` / `rename ... (N%)` / `mode change` のサマリ行を git と同形式で出力する。メッセージなしの commit は exit 1。コミットメッセージの対話的エディタは未対応。未対応の主なオプションは「既知の差分・制限」を参照 |
| `log` | 対応 | はい | 既定、`--oneline`、`--pretty` の主要プリセット、`--format` / `format:` / `tformat:`、`-<n>`、`-n` / `--max-count`（`-n -1` は無制限）、`--all`、`--first-parent`、`--author-date-order`、`--date`、`-p` / `--patch` / `--stat` / `--name-only` / `--name-status` / `-s` / `--no-patch`、`%t/%p/%ad/%ai/%aI/%cd/%cI/%b/%B/%D/%d`、`--graph`、`-- <path>`、`A..B` / `^A` / `<rev>^@` / `<rev>^!`。graph は linear / branch / 2-parent merge に対応し、`--graph -p` の diff 出力は raw `ByteArray` のパスを保持する。rev 名と既存 path 名が衝突する引数は `--` なしでは拒否して exit 128、`--` 以降は pathspec として扱う。`--reverse` / `--topo-order` などは `rev-list` と異なり未対応（詳細は「既知の差分・制限」参照）。disconnected root の visual-root indent、octopus merge、pathspec 併用時の history simplification は未対応 |
| `diff` | 対応 | はい | xdiff 互換の change compaction。`--cached` / `--staged` / `--stat` / `--name-only` / `--name-status` / `--exit-code` / `--quiet` / `-U<n>` / `--unified[=<n>]` / `--no-color`、`-M[<n>]` / `--find-renames[=<n>]` / `--no-renames`。exact rename と Git の chunk 類似度による similarity rename（既定 50%、`R<score>`）に対応。`index <old>..<new>` の短縮長は `core.abbrev` に従い、衝突時は `ObjectReader` で一意になるまで伸長する。tracked FIFO / socket / device は読み取りでブロックせず `unsupported file type` で失敗する。binary patch は未対応。未対応の主なオプションは「既知の差分・制限」を参照 |
| `show` | 対応 | はい | commit / annotated tag / tree / blob。`--stat` / `--name-only` / `--format` / `-s` / `--no-patch` / `--oneline`。binary の mode-only change は `Bin`、worktree 比較は `Bin N -> M bytes` |
| `status` | 対応 | はい | porcelain v1 / v2 / short / long。`-z`、`-b`、`-u` / `--untracked-files`、`--ignored[=no|traditional|matching]`、pathspec、サブディレクトリ相対の short/long、空白パスの quote、staged rename（exact / similarity、v2 は `R<score>`）。`--porcelain=v2` と v1 rename の oldPath は tracked の非 UTF-8 パスを raw `ByteArray` のまま保持する。未追跡ファイルの非 UTF-8 作業ツリーパスは引き続き未対応（「既知の差分・制限」参照）。ユーザー向けヒントは `git ...` ではなく `kgit add` / `kgit reset` / `kgit checkout` / `kgit config set` などを案内する |
| `checkout` | 部分対応 | はい | branch / commit / path / `--detach` / `-b` / `-B` / `--ours` / `--theirs` / `-2` / `-3`（競合 stage は保持）。`.git` パスを拒否。非 commit（tree/blob）への branch checkout は git と同じ fatal 128。path checkout は source に無い index パスを削除しない。staged deletion 後に worktree へ残った untracked file は削除せず拒否。checkout 成功時に merge state を削除。skip-worktree を保持。ref 公開失敗時は index bytes / 作業ツリーを正確に復元 |
| `switch` | 部分対応 | はい | `-c` / `-C` / `--detach`。checkout と同じ公開順序 |
| `branch` | 対応 | はい | 一覧、作成、削除、`-d` / `-D`、`-a` / `--all` / `-r` / `--remotes` / `-l` / `--list` / `-v` / `--verbose` / `-q` / `--quiet` / `-f` / `--force`、`-m` / `-M`、`--show-current`。`-r` / `--remotes` は remote-tracking branch だけを表示する。detached HEAD は `(HEAD detached at/from ...)`、reflog に checkout entry が無い場合は `(no branch)` を表示する。現在ブランチを rename 先に指定した `-M` は拒否。同じ branch を別の linked worktree で checkout・rename・削除する操作は worktree 所有権を検査して拒否し、rename 時は全 worktree の HEAD を追従する。upstream ref 消失時は HEAD への merge 判定にフォールバック。未対応の主なオプションは「既知の差分・制限」を参照 |
| `reset` | 部分対応 | はい | `--soft` / `--mixed` / `--hard`、pathspec reset（ファイル/ディレクトリ置換を含む）。skip-worktree を materialize しない。dirty な assume-unchanged / skip-worktree は拒否。ref 公開失敗時は index bytes / 作業ツリーを操作前の状態へ復元 |
| `merge` | 部分対応 | はい (単一 merge base) | ff / 3-way / conflict / `--ff` / `--no-ff` / `--ff-only` / `--abort` / `--quit` / `--continue` / `--squash` / `--no-commit` / `--no-edit` / `-m` / `-m<message>` / `--message=<message>` / `--into-name <name>` / `--` 終端。`--no-edit` は既定のマージメッセージをそのまま使う。非冗長な 3 個以上の head の clean octopus merge（`--no-ff` / `--no-commit` / `--squash` / 既定メッセージ / 親の縮約）に対応。2 head の conflict は MERGE_HEAD / MERGE_MSG / 3-stage index / worktree marker を公開し、`commit` / `merge --continue` / `merge --abort` に対応。effective head が 3 頭以上で conflict した場合は git 同様に state を残さず exit 2。`merge.ff` の true/false/only を通常 merge・`--no-commit`・octopus に適用し、false の場合は `MERGE_MODE=no-ff` と HEAD を第一親にした親順を記録する。` into <branch>` 既定メッセージ、skip-worktree / assume-unchanged のローカル変更保護、`merge.conflictStyle`、`AUTO_MERGE`、`MERGE_MSG` の conflict 一覧、rename の基本検出に対応。ORIG_HEAD は target 解決後、unmerged index 以外の失敗でも git 同様に残す。fast-forward は未変更 path の staged/unstaged 変更を保持し、touched path のみ検査する。ローカル変更の exit code は 3-way 2 / ff 1。`--squash` は HEAD を動かさず、fast-forward では `SQUASH_MSG` のみ、非 fast-forward の clean な結果では `SQUASH_MSG` と `AUTO_MERGE`、conflict では `SQUASH_MSG`・`MERGE_MSG`・`AUTO_MERGE` を書く。`commit` は `SQUASH_MSG`（conflict 時は `MERGE_MSG` も連結）を再利用し、`MERGE_MSG` は `# Conflicts:` 行も含めてそのまま使う。`merge --continue` は `MERGE_MSG` から先頭 `#` の行を strip して使う（いずれも git 2.56.1 と比較）。`--quit` は `SQUASH_MSG` を残す。未対応の主なオプションは「既知の差分・制限」を参照 |
| `tag` | 対応 | はい | lightweight / annotated、一覧、削除、`-f`。`show` は tag header を表示 |
| `reflog` | 部分対応 | はい | `show`（既定）/ `show -- <ref>` の `--` 終端 / `--oneline` / `-n` / `--format` / `--all`、`expire --expire=<time> --expire-unreachable=<time> [--all] [<ref>...]`（位置引数の ref 指定、`-n` dry-run、`--updateref`、`--verbose`）、`delete <ref>@{n}`（`-n` dry-run、`--updateref`）。`--all` と ref 引数の併用は `expire` は受理し、`show` は拒否する（`delete` は `--all` 自体を拒否）。`--rewrite` と絶対日付/approxidate は未対応 |
| `remote` | 部分対応 | はい | 引数なし / `-v` の一覧、`add`、`remove` / `rm`、`rename`（fetch refspec・`refs/remotes/<name>/*`・`branch.<b>.remote` を追従）、`get-url [--push]`、`set-url [--push]`、`prune [-n]`（negative refspec・symbolic ref・source-only refspec・object id 固定の宛先・invalid refspec・全 symref の dangling 警告・一括削除）、`set-head (-a|-d|<branch>)`（unborn / detached HEAD・reflog `remote set-head`）、`set-branches [--add]`（mirror・source-only refspec）。`show` / `update` と複数 URL は未対応 |
| `fetch` | 部分対応 | はい (ローカル) | ローカルパス / `file://` URL の bare / non-bare 取得元。既定 fetch、refspec（wildcard・宛先・`:dst`・negative）、`--prune` / `--tags` / `--no-tags` / `--force` / `--dry-run` / `-q` / `--all`、FETCH_HEAD、remote-tracking ref / reflog / `refs/remotes/<remote>/HEAD` 更新、fetch refspec が空の場合は同一 remote の `branch.<name>.merge` を優先し、なければ remote HEAD を FETCH_HEAD のみへ取得（object もコピー）、source-only refspec、non-fast-forward と tag 上書きの拒否。短オプション結合（`-qf` など）と `--` 終端に対応。local branch を any worktree が checked out している場合、最初の ref 更新前に更新・prune を拒否して exit 128 にする。HTTP/HTTPS/SSH/git:// の network transport、`--depth`、`--set-upstream`、`--prune-tags` は未対応 |
| `push` | 部分対応 | はい (ローカル) | ローカルパス / `file://` URL の bare / non-bare 宛先。branch / tag の作成・更新・削除、`--all` / `--tags` / `-u` / `--force` / `-n` / `--dry-run` / `-q`、wildcard refspec、tag の DWIM 削除、`push.default`（simple / current / upstream / nothing）、fast-forward と tag 上書きの拒否、remote-tracking ref と reflog 更新。`-n` / `--dry-run` は更新予定を stderr に出し remote を変更しない。`--all` と `--tags` の併用は exit 128 で拒否する。短オプション結合（`-qf` など）と `--` 終端に対応。宛先で checked out な branch の更新・削除は `receive.denyCurrentBranch`（既定 refuse、ignore / warn / updateInstead を含む）に従って拒否・警告・作業ツリー更新する。HTTP/HTTPS/SSH/git:// の network transport、hooks、`--mirror` は未対応 |
| `worktree` | 部分対応 | はい | `add`（new / existing branch / detached / `-b` / `-B` / `--no-checkout` / `-f` / `-q`）、`list` / `--porcelain` / `-v|--verbose`、`remove`（`-f` / `-f -f`）、`move`（`-f -f` で lock 解除移動）、`repair`（移動した linked worktree / common repo、欠損・破損 `.git`）、`prune`（`-n|--dry-run` / `-v|--verbose` / `--expire <time>`）、`lock` / `unlock`（`--reason` / `--reason=<string>`）。`add` / `remove` / `move` / `lock` は `--` 終端を受け付け、`prune` は余分な位置引数（`--` の後を含む）を usage 129 で拒否する（`--` のみは受理）。per-worktree の HEAD / index / logs / ORIG_HEAD / COMMIT_EDITMSG と `.lock` ファイル、common の objects / refs / config。bare / unborn common repo にも対応。`--track` / `--orphan` は未対応。`extensions.worktreeConfig` 有効時は新規 worktree に `config.worktree` を引き継ぐ。branch は複数 worktree で同時に checkout できず、`rev-parse --git-common-dir` が common directory を返す |
| `fsck` | 部分対応 | はい | object の strict 読み込み、commit / tree / tag のリンク、ref / reflog / index の参照、missing / broken link / dangling / unreachable / root / tags、exit code の bit mask。`--verbose` の詳細出力、cache-tree 検証、strict 警告、pack index 単体の破損検出は未対応 |
| `gc` | 部分対応 | はい | `git verify-pack` / `git fsck` が受理。既存 pack に含まれる object を新しい pack に重複させない。非 delta、古い pack は削除しない。到達不能オブジェクトは削除しない。pack の検証完了後に `gc.reflogExpire` / `gc.reflogExpireUnreachable` に従って reflog をロック付きで書き換える。stdout は常に空で、進捗（`Packed ...` / `Removed ...`）と警告は stderr に出す（`-q` / `--quiet` は抑止）。`--prune` / `--prune=<value>` は指定値（`now` や `2.weeks.ago` など）をメッセージに含めて exit 128 で拒否する |
| `count-objects` | 対応 | はい | `-v` / `-H` / `--human-readable`。loose `size` は割り当てブロックではなく論理サイズ |
| `verify-pack` | 部分対応 | はい | delta chain の depth / base は一致。`kgit.*` の上限を使用。delta entry の `size` 列は解決後サイズで git と異なる |
| `clone` | 部分対応 | はい (ローカル) | ローカルパス / `file://` URL。通常 / bare、`-b` / `--branch`（`-bmain` のような連結も可、tag 指定は detached）、`--no-checkout`、`--` 終端、ref 配置と worktree を git と比較。detached source は caller の `init.defaultBranch`（コマンドライン `-c` と global / system config。source の local config は参照しない。未設定時は Git の組み込み既定 `master`）と一致する branch を選び、なければ同一 commit の branch 名順で選ぶ。kGit 自身の `init` 既定は `main` だが、detached clone の候補優先は git clone と同じく caller の `init.defaultBranch` 未設定時に `master` を使う。quiet でなければ stderr に `Cloning into '<dir>'...` と `done.` を出力する。宛先なしや 3 引数以上は usage 129。bare の既定ディレクトリ名、symlink 宛先、権限、reflog を git に合わせる。`--depth` / `--shared` / `--mirror` / `-o` は未対応。CLI は一時ディレクトリを排他的に所有 |
| `help` | 対応 | 対象外 | `-h` / `--help` / `help <command>`。git のコマンドではない |

CLI パーサは git と同様に短オプションの結合と値の連結（`merge -mmsg`、`update-ref -mreason`、
`clone -bmain`、`fetch` / `push` の `-qf` など）と `--` 終端（`merge`、`log`、`rev-list`、
`update-ref`、`clone`、`fetch`、`push`、`reflog show -- HEAD`、
`worktree add` / `remove` / `move` / `lock --`）を受け付けます。`log` / `rev-list` の
`-n -1` / `--max-count -1` は git と同じく無制限を意味します。

usage エラーと終了コードは、`cat-file` / `symbolic-ref` / `clone` / `verify-pack` と
`worktree prune` の余分な位置引数が 129 です。`rev-parse` は無引数で stdout / stderr とも空の
まま exit 0、`write-tree` は余分な位置引数を無視して exit 0、メッセージのない `commit` は
exit 1 で終了します。ユーザー向けヒントは `git ...` ではなく `kgit add` / `kgit reset` /
`kgit checkout` / `kgit config set` などの kGit 側のコマンドと設定を案内します。

## オブジェクト・refs・index・pack

| 機能 / 形式 | 状態 | git 2.56.1 で検証 | 備考 |
| --- | --- | --- | --- |
| loose object の読み書き | 対応 | はい | zlib / SHA-1 は Pure Kotlin。`git fsck --strict` が受理。壊れた loose は同じ id の pack に fallback し、`hash-object -w` で修復できる |
| blob / tree / commit / tag の encode/decode | 対応 | はい | 不正なヘッダ・サイズ・型を拒否。空メッセージで末尾が改行の commit/tag も受理 |
| 壊れた pack の隔離 | 対応 | はい | 無関係な破損 pack があっても正常 pack / loose で読み書きを継続。対象 object が破損 pack にしかない場合だけエラー |
| pack v2/v3 の読み込み | 対応 | はい | `git gc --aggressive` が作った pack を読む。delta chain 深さの既定上限は 4095 |
| ofs-delta / ref-delta の解決 | 対応 | はい | pack 間 delta、循環検出、深さ・累積展開量の上限。delta stream 長と解決後サイズを区別 |
| idx v1 の読み込み | 対応 | いいえ (合成 fixture) | CRC32 がないため entry CRC 検証なし。git 生成の v1 は未検証 |
| idx v2 の読み込み | 対応 | はい | fanout / offset / large-offset / checksum を検証。通常 read は CRC mismatch を許容し、verify-pack は厳密に検証 |
| 任意名の pack / idx ペア | 対応 | はい | `pack-<40hex>` 以外の `<name>.pack` + `<name>.idx` も読む |
| pack v2 / idx v2 の書き出し | 対応 | はい | 非 delta。`git verify-pack` / `git fsck` が受理 |
| 空 pack の書き出し | 対応 | はい | 32 byte の空 pack を git が受理 |
| SHA-256 リポジトリ | 未対応 | 対象外 | SHA-1 前提。objectFormat=sha256 は拒否 |
| repository format 1 | 対応 | はい | version 0 / 1 を受理。version 1 の未知 extension は拒否 |
| loose ref / packed-refs | 対応 | はい | loose が packed より優先。ロック付き更新 |
| シンボリック `HEAD` | 対応 | はい | detached HEAD も含む |
| one-level / pseudo-ref | 対応 | はい | 大文字の `ORIG_HEAD` / `MERGE_HEAD` / `FETCH_HEAD` / `CHERRY_PICK_HEAD` / `REVERT_HEAD` / `REBASE_HEAD` / `BISECT_HEAD` / `AUTO_MERGE` などを解決・更新する。lowercase one-level root ref は `.git/config` などの通常ファイルと区別するため ref として扱わない（未対応） |
| reflog の追記 | 対応 | はい | commit / branch / checkout / merge / reset / tag / update-ref が追記。`core.logAllRefUpdates` の `true` / `false` / `always` を尊重し、`false` でも既存 reflog には追記する（新規作成のみ抑止）。`gc` は `gc.reflogExpire` / `gc.reflogExpireUnreachable` に従って古い entry を削除する |
| linked worktree | 対応 | はい | `add` / `list`（`-v` / prunable / locked）/ `remove` / `move` / `repair` / `prune`（`-n` / `-v` / `--expire`）/ `lock` / `unlock`、metadata、branch の worktree 所有権、per-worktree HEAD / index / logs / `.lock`、common の object / ref と `rev-parse --git-common-dir` を git と比較 |
| per-worktree config | 対応 | はい | `extensions.worktreeConfig`、`config --worktree` の set / get / list / unset、worktree 間の分離、新規 worktree への引き継ぎ、`status.renames` の上書きを比較 |
| index v2 / v3 / v4 の読み書き | 対応 | はい | エントリ順、stat、stage、checksum、拡張を検証。v4 は Git の varint encoding による prefix strip + suffix 形式で、8-byte padding なし |
| index 拡張の保持 | 部分対応 | はい | 未知の optional 拡張は保持。TREE は更新時に破棄。split index は未対応 |
| skip-worktree | 対応 | はい | status / diff / add / rm に加え、checkout / reset / path checkout でも materialize せず flag を保持 |
| intent-to-add | 対応 | いいえ (単体テスト) | index flag、status、diff、tree からの除外を検証 |
| gitlink (submodule) エントリ | 部分対応 | はい (index / diff / add / checkout) | gitlink の保持、add -u / add -A / commit -a、diff の `Subproject commit`、checkout / reset / clone の空ディレクトリ作成に対応。submodule の初期化・更新自体は未対応 |
| `core.ignorecase` | 対応 | はい | status / add / checkout / `.gitignore` のパス照合を case-insensitive にする。明示 pathspec の綴りを index に記録し、既存 index のディレクトリ綴りを再利用する。case 衝突する不正な index は add 時に fail-closed。`core.precomposeunicode` は未対応 |
| `core.autocrlf` / `.gitattributes` | 部分対応 | はい | `core.autocrlf` の true / input / false、`core.eol`、`text` / `-text` / `text=auto` / `eol=lf` / `eol=crlf` / `binary`、`diff` / `-diff`、`merge` / `-merge` / `merge=binary` に対応。`text=auto` は明示 `eol` があっても NUL を含むバイナリを変換対象外にする。パターンは WildMatch と C-quoted 形式に対応し、`$GIT_DIR/info/attributes` を `.gitattributes` より優先して読む。`filter` / `working-tree-encoding` / `ident` とユーザー定義 `[attr]` マクロは未実装のため、選択されたパスの clean / smudge を fail-closed に拒否し、対象ファイルを扱う add / status / hash-object / checkout を失敗させる。`core.safecrlf` は未対応。config の非 UTF-8 値は別キーを編集して save しても raw bytes を保持する |
| 非 UTF-8 パス | 部分対応 | 一部 | index / tree は raw bytes を保持。作業ツリー操作は UTF-8 往復を要求。symlink target は JVM / Wasm では raw bytes を保持 |
| shallow repository | 対応 | はい | `.git/shallow` の境界で RevWalk / merge-base / 到達可能性を止める。shallow source の clone は境界をコピー。`--depth` 作成は未対応 |
| `objects/info/alternates` | 対応 | はい | loose / pack / cross-pack delta を alternates から読む。gc は alternates 先を変更せず、必要な object を primary pack にコピー |

## 作業ツリー・履歴・差分

| 機能 | 状態 | git 2.56.1 で検証 | 備考 |
| --- | --- | --- | --- |
| `status --porcelain` | 対応 | はい | add / commit / checkout / merge 後の clean 判定を比較。skip-worktree / assume-unchanged、gitlink、`-uall` に対応 |
| `.gitignore` / `core.excludesFile` | 対応 | はい | 相対・絶対・`~/`、ネスト、BOM、POSIX character class、`**`、case-insensitive。`~user` は未対応 |
| 実行ビット / symlink | 対応 | はい (POSIX) | `core.filemode` を尊重。Windows の filemode 完全互換は未検証 |
| FIFO / socket / device | 対応 | はい | git 同様に worktree 走査・status で無視し、読み取りでハングしない。tracked FIFO への add は拒否し、tracked FIFO の diff はブロックせず `unsupported file type` で失敗する |
| checkout / reset / merge の作業ツリー更新 | 部分対応 | はい | 失敗時の rollback と衝突検査、ignored untracked の上書き、skip-worktree の保持を含む。ref 公開失敗時は index bytes と作業ツリーを正確に復元。ref 公開後の crash は復旧しない |
| `.git` パス防御 | 対応 | はい | tree / index に `.git` コンポーネント（大文字小文字・HFS/NTFS 変種を含む）がある場合、checkout / reset / merge / clone を変更前に拒否 |
| リビジョン構文 | 対応 | はい | `^`、`~n`、`^{}`、`^{commit}`、`^{tree}`、`^{blob}`、`A..B`、`A...B`、`^A`、`HEAD@{n}`、`@{u}` |
| index の `:path` 構文 | 未対応 | 対象外 | `commit:path` / `tree:path` は対応 |
| unified diff | 対応 | はい | git の xdiff change compaction と byte 一致する代表ケース。`-U<n>`、`--no-color`、`--exit-code` / `--quiet` |
| `diff --cached` / `--stat` / `--name-only` / `--name-status` | 対応 | はい | 長いパスの切詰め、バー配分、unmerged 行を含む |
| unmerged path の diff | 対応 | はい | `diff HEAD` / `diff` が worktree と HEAD を比較。combined diff は代表形 |
| バイナリ diff | 部分対応 | はい | binary 判定とメッセージ。完全な git の binary patch は未対応 |
| gitlink diff | 対応 | はい | `Subproject commit <sha>` として比較し、削除バイナリ扱いしない |

## ブランチ・マージ・保守・clone

| 機能 | 状態 | git 2.56.1 で検証 | 備考 |
| --- | --- | --- | --- |
| branch の作成・一覧・削除 | 対応 | はい | 現在ブランチ、未マージ削除の拒否、reflog、`-m`、`--show-current` |
| checkout / switch | 部分対応 | はい | branch / commit / path / detach / force。公開失敗時は index bytes / 作業ツリーを復元 |
| reset (soft / mixed / hard) | 部分対応 | はい | HEAD・index・作業ツリーの更新。skip-worktree を保持。公開失敗時は index bytes / 作業ツリーを復元 |
| tag (lightweight / annotated) | 対応 | はい | 一覧、削除、force update、tagger |
| fast-forward merge | 部分対応 | はい | HEAD・worktree・reflog を比較。無関係な unstaged change を保持。公開失敗時は index bytes / 作業ツリーを復元 |
| 3-way merge | 部分対応 | はい (単一 base) | 非衝突 merge、同一ファイルの非重複変更、`merge.conflictStyle`、`AUTO_MERGE` |
| conflict marker / index stage | 部分対応 | はい | content / add-add / modify-delete / binary の代表形。diff3 / zdiff3 marker に対応 |
| `merge --abort` / `--no-commit` | 部分対応 | はい | merge state と作業ツリーの復元を比較。state は作業ツリー更新前に確定。ORIG_HEAD 無しでも state を掃除 |
| rename の merge | 部分対応 | はい | exact blob と類似度 50% 以上の基本検出。rename/rename・rename/delete・rename/add は変更前に fail-closed。rename+modify は rename 先で 3-way merge |
| recursive merge base (criss-cross) | 未対応 | 対象外 | 複数 base を検出したら変更前に明示拒否 |
| file/directory conflict | 未対応 | 対象外 | `p` と `p/...` が同時に現れるケースを拒否 |
| diff / status の rename detection | 対応 | はい | exact rename と similarity rename（Git の chunk 類似度、既定 50%）を `R<score>` で表示。`-M<n>` の閾値も比較 |
| gitattributes merge driver | 未対応 | 対象外 | `merge=...` / custom driver を無視 |
| octopus merge | 部分対応 | はい | 非衝突の 2 個以上の head、redundant head の縮約、`--no-ff` / `--no-commit` / `--squash`、parent 順、MERGE_HEAD / MERGE_MODE、SQUASH_MSG、commit 後の parent を比較。2 head conflict の MERGE_HEAD / MERGE_MSG / conflict index / abort / continue / commit と、3 head 以上の abort も比較 |
| `reflog` | 部分対応 | はい | `show`（既定）/ `show -- <ref>` の `--` 終端 / `--oneline` / `-n` / `--format` / `--all`、`expire --expire=<time> --expire-unreachable=<time> [--all] [<ref>...]`（位置引数の ref 指定、`-n` dry-run、`--updateref`、`--verbose`）、`delete <ref>@{n}`（`-n` dry-run、`--updateref`）。`--all` と ref 引数の併用は `expire` は受理し、`show` は拒否する（`delete` は `--all` 自体を拒否）。`--rewrite` と絶対日付/approxidate は未対応 |
| `remote` | 部分対応 | はい | 一覧 / `-v` / add / remove / rename / get-url / set-url / prune（negative refspec・symbolic alias・invalid refspec・dangling HEAD）/ set-head（dangling・unborn・detached）/ set-branches（mirror）の config・tracking ref・出力を git と比較 |
| `for-each-ref` | 部分対応 | はい | 既定形式、主要 format atom、sort、count、shell、pattern を git と比較 |
| `fsck` | 部分対応 | はい | object / ref / reflog / index の検証、missing / dangling / unreachable / root を git と比較 |
| `describe` | 部分対応 | はい | tag 距離、`--tags` / `--always` / `--long` / `--match` / `--exclude` / `--all` / `--first-parent` / dirty を git と比較 |
| `clean` | 部分対応 | はい | dry-run / force / ディレクトリ / ignored / exclude / pathspec / nested repo を git と比較 |
| `gc` | 部分対応 | はい | 到達可能 object を 1 pack に。非 delta、メモリ上、古い pack は残す。alternates 先は変更しない。pack 検証後に `gc.reflogExpire` / `gc.reflogExpireUnreachable` に従う reflog 期限切れをロック付きで実行する |
| `count-objects` | 対応 | はい | `count` / `in-pack` / `packs` / `size-pack` などを比較 |
| `verify-pack` | 部分対応 | はい | pack / idx の検証。delta entry の `size` 列のみ git と異なる |
| ローカル clone | 対応 | はい | 通常 / bare、HEAD branch、remotes、tags、worktree。既定ディレクトリ名、symlink 宛先、権限、reflog を比較 |
| shallow source の clone | 対応 | はい | `.git/shallow` をコピーし、存在しない親を要求しない |
| 共有 object の clone (`--shared`) | 対応 (読み込み) | はい | alternates 経由で読む。`clone --shared` 自体の作成は未対応 |
| fetch（ローカル） | 対応 | はい | 既定 fetch、refspec、`--prune` / `--tags` / `--force` / `--all`、FETCH_HEAD、reflog、checked-out branch の更新・prune 拒否、non-fast-forward / tag 上書き拒否を git と比較 |
| push（ローカル） | 対応 | はい | branch / tag の作成・更新・削除、force、`-u`、remote-tracking ref、checked-out branch の保護（`receive.denyCurrentBranch`）と `push.default` を git と比較 |
| file URL transport | 対応 | はい | `clone` / `fetch` / `push` の `file://` / `file://localhost`、percent-encoding を比較 |
| network transport | 未対応 | 対象外 | HTTP / HTTPS / SSH / git:// は対象外 |

## 破壊的操作の公開順序

checkout / reset / merge は、ref と reflog のロックを取得して期待値を検証してから
index / 作業ツリーを変更し、成功後に ref を公開します。失敗時の扱いは次のとおりです。

1. **ロック取得・期待値検証の失敗**: index / 作業ツリー / HEAD / reflog は変更しません。
   `HEAD.lock`、branch の `<ref>.lock`、reflog の `<log>.lock` のいずれかが既に存在する
   場合や、操作中に HEAD / branch が変わった場合はここで失敗します。
2. **作業ツリー / index 更新の失敗**: `WorktreeUpdater` が変更前の内容へロールバック
   します。ref はまだ公開されていません。
3. **ref 公開の失敗**: すでに公開した ref を可能な範囲で元に戻し、checkout / reset /
   fast-forward / 完了済み merge では index ファイルを操作前の byte 列へ、作業ツリーを
   操作前の内容・symlink target・実行ビットへ復元します。staged 変更、unstaged 変更、
   強制 checkout / hard reset の上書き対象、untracked ファイルもスナップショットに
   含まれます。復元自体に失敗した場合は、元のエラーと復元エラーを合わせた例外を返し、
   成功したとは報告しません。ref / reflog / index のロックは、取得したトランザクションが
   それぞれ一度だけ解放します。
4. **reflog の公開失敗**: ref 公開後に reflog を書けなかった場合は警告として返します。
   ref は既に移動しているため、reflog の欠落を理由に操作全体を失敗扱いにはしません。
   reflog のロック取得自体は作業ツリー変更前に行うため、ロック競合時は何も変更されません。
   `core.logAllRefUpdates=false` のときはロック自体を取得しません。

merge の conflict / `--no-commit` は、`ORIG_HEAD`、`MERGE_MSG`、`MERGE_MODE`、
`MERGE_HEAD`、`AUTO_MERGE` を作業ツリー / index の公開より先に書きます。`ORIG_HEAD` を先、
`MERGE_HEAD` を最後に書くため、`MERGE_HEAD` が存在すれば `ORIG_HEAD` も存在します。
state の書き込みに失敗した場合は変更前の state に戻し、作業ツリー / index は触りません。
state 公開後に conflict の index / 作業ツリー公開が失敗した場合は、state files を削除
（元の state があれば復元）し、作業ツリー / index をロールバックします。

`gc` は refs、`HEAD`、index、reflogs、および `MERGE_HEAD` / `ORIG_HEAD` /
`CHERRY_PICK_HEAD` / `REVERT_HEAD` / `REBASE_HEAD` を到達可能性の根として扱い、
到達可能な loose object を pack します。shallow 境界と alternates 先も考慮します。
削除するのは、新しい pack の検証後に pack 済みになった loose object だけです。
到達不能な loose object は削除しません。`gc` の stdout は空で、進捗と警告は stderr に
出力します。`gc --prune` / `gc --prune=<value>` は、ref 作成と削除を排他する
共通ロックがなく、再検証後に作られた ref が削除対象の object を指し得るため、
リポジトリを変更せず、指定値（`now` や `2.weeks.ago` など）をメッセージに含める
エラーで exit 128 を返して拒否します。
reflog の期限切れは、pack の書き出し・全 entry の検証・loose object の削除がすべて
成功した後に実行します。書き換える reflog ごとに `<log>.lock` を `createNew` で排他
取得してから置換するため、ロック競合や書き込み失敗では元の reflog を残して警告にし、
成功した pack や削除済み loose object を巻き戻しません（pack や到達可能性の検証に
失敗した場合は reflog に触れません）。

clone の CLI は常に宛先の兄弟ディレクトリに一時ディレクトリを作成し、その
ディレクトリだけを排他的に所有します。失敗時は一時ディレクトリだけを削除します。
既存の空ディレクトリは空のままなら置換され、チェック後に別プロセスがファイルを
作った場合は rename が失敗し、そのファイルを削除しません。symlink の宛先は実体の
ディレクトリへ clone し、リンク自体は残します。コアの `CloneService` は
`ownsDestination = false` が既定で、失敗時に宛先を削除せず、部分的な内容を
`CloneDestinationNotOwnedException` で報告します。`ownsDestination = true` は、
呼び出し元が宛先を排他的に所有している場合にだけ使用できます。

### 残る crash window

プロセスが強制終了した場合、次の境界は自動復旧しません。これはトランザクションの
失敗処理ではなく、クラッシュリカバリ用ジャーナルを持たないことによる制限です。

- checkout / reset / fast-forward / 完了済み merge で、index / 作業ツリーの公開後かつ
  ref 公開前に crash すると、古い HEAD と新しい index / 作業ツリーが残る可能性があります。
  この境界の復旧ジャーナルはありません。
- merge では state files 公開後かつ worktree / index 公開前に crash すると、merge 状態だけが
  残ります。`kgit-cli merge --abort` は `MERGE_HEAD` と `ORIG_HEAD` から復旧できます。
- ref 公開後かつ reflog 公開前に crash すると、ref は移動しているのに reflog entry が
  欠ける可能性があります。
- `gc` は到達不能オブジェクトを削除しないため、prune 中の crash による未到達 object の
  消失はありません。stale な `MERGE_HEAD.lock` が残った場合、merge / reset は失敗します。
  実行中の操作がないことを確認したうえで手動で削除してください。
- CLI clone の一時ディレクトリは通常の失敗では削除しますが、SIGKILL では
  `.kgit-clone-*` が残る可能性があります。

## 実行した相互運用テスト

git がある環境で実行され、git が無い環境ではスキップされます。

| テスト | 内容 |
| --- | --- |
| `kgit-core` `GitCliInteropTest` / `GitValidityInteropTest` | kGit と git の双方向オブジェクト読み書き、`git fsck`、git が受理する commit/tag/config |
| `kgit-core` `IndexInteropTest` | index v2/v3/v4、checksum、stage、git との round-trip |
| `kgit-core` `TreeBuilderInteropTest` | tree ID と並び順を git と比較 |
| `kgit-core` `PackInteropTest` / `Stage4BPackInteropTest` | `git gc --aggressive` の pack、複数 pack、破損検出、kGit pack の受理、任意名 pack |
| `kgit-core` `MergeBaseInteropTest` | merge-base を git と比較 |
| `kgit-core` `MyersDiffInteropTest` / `ThreeWayMergeInteropTest` | xdiff のハンク配置、merge-file の clean/conflict 判定を fuzz 比較 |
| `kgit-core` `MergeConflictStyleInteropTest` | diff3 / zdiff3 marker と `git merge` を比較 |
| `kgit-core` `Checkout/Reset/MergePublicationOrderingTest` | ref/reflog ロック、公開失敗、merge state 書き込み失敗の rollback |
| `kgit-core` `WorktreeRollbackExactnessTest` / `WorktreePathSafetyTest` | staged / unstaged / forced checkout / hard reset の復元、`.git` パス拒否 |
| `kgit-core` `RefTransactionLockOwnershipTest` | lock の二重解放を防ぎ、置換された lock を保持すること |
| `kgit-core` `GcServiceTest` | state root の到達可能性、`--prune=now` の拒否、未到達 object を削除しないこと |
| `kgit-core` `CloneServiceTest` | 非所有 destination の部分内容保持、所有 destination のみ cleanup |
| `kgit-core` `ShallowRepositoryTest` / `CliShallowInteropTest` | `.git/shallow` 境界、log/gc/clone |
| `kgit-core` `AlternatesInteropTest` / `CliAlternatesInteropTest` | `git clone --shared` の読み込み、循環 alternates、gc |
| `kgit-core` `LineEndingInteropTest` / `GitAttributesTest` | `core.autocrlf` / `.gitattributes` の blob・status・checkout |
| `kgit-core` `CaseInsensitiveInteropTest` | `core.ignorecase` の status / add / checkout / ignore |
| `kgit-core` `SkipWorktreeInteropTest` | skip-worktree の reset / checkout / path checkout と flag 保持 |
| `kgit-core` `ObjectRobustnessInteropTest` | corrupt loose の pack fallback、修復、CRC / trailing garbage の寛容性 |
| `kgit-core` `DiffServiceInteropTest` / `CliDiffExitCodeInteropTest` | unmerged / gitlink / `--exit-code` / `--quiet` |
| `kgit-core` `CliWildMatchInteropTest` | branch pattern と `.gitignore` の wildmatch / POSIX class |
| `kgit-cli` `CliStage2InteropTest` / `CliPathspecRefSafetyInteropTest` | add / rm / ls-files / status / index / pathspec / `.gitignore`、空 pathspec・末尾 `/`・update-ref |
| `kgit-cli` `CliStage3AInteropTest` / `CliLogStatusShowInteropTest` | revision / range / log / diff / show、log format、status short |
| `kgit-cli` `CliStage3BInteropTest` | branch / checkout / switch / reset / tag |
| `kgit-cli` `CliStage3CInteropTest` / `CliDiffMergeFixInteropTest` | ff / 3-way / conflict / abort / merge commit / rename safety / fsck |
| `kgit-cli` `CliStage4BInteropTest` / `CliCloneRefEdgeInteropTest` | gc / count-objects / verify-pack / clone の ref 配置、worktree、既定名、reflog |
| `kgit-cli` `CliNonRegularFileInteropTest` | FIFO / socket / unreadable file / raw symlink target |
| `kgit-cli` `CliGlobalConfigInteropTest` | global config / include / EMAIL / default excludes |
| `kgit-cli` `CliReflogRevParseInteropTest` | `core.logAllRefUpdates`、`HEAD@{n}`、rev-parse オプション |
| `kgit-cli` `JsCliHostTest` | Node.js の実ファイルで init → add → commit → log → status、OkioFileStore 契約、`.git` ファイル探索 |
| `kgit-cli` `MacosNativeCliHostTest` | Native の実ファイルで同じフロー、OkioFileStore 契約、`.git` ファイル探索 |
| `scripts/interop-smoke.sh` | init → add → commit → log → diff → gc → clone の一気通貫 |
| `kgit-cli` `CliDifferentialFuzzInteropTest` | シード固定の差分 fuzz。ランダムな worktree 変更・refs・pathspec・config・merge/reset/checkout を git と kGit に同じ順序で適用し、HEAD/refs/index/worktree/到達可能 object/reflog/merge state/read 出力を毎 step 比較する。通常実行の既定は 6 seeds × 30 steps（`DEFAULT_SEEDS=6` / `DEFAULT_STEPS=30`）。実施済みキャンペーンは 50 seeds × 40 steps（reflog と exact rename 比較を有効化） |
| `kgit-cli` `CliFuzzRegressionInteropTest` | fuzz で見つかった checkout の非 commit 拒否、ignored pathspec の exit 1、empty tree の合成、annotated tag to tree の rev-list、detached HEAD 表示、`commit -a` 失敗時の index 不変性、`gc` の reflog 期限切れ、exact rename の status/diff 表示、fast-forward のローカル変更規則、untracked file の保持 |

`scripts/interop-smoke.sh` は次を確認します。

1. kGit の init / add / commit 後に `git fsck --strict` が成功する
2. `git status --porcelain` が空になる
3. `git log` が kGit の commit を表示し、`kgit-cli log --oneline` と一致する
4. 作業ツリー変更後の `kgit-cli diff` が `git diff` と一致する
5. kGit の `gc` が作った pack を `git verify-pack` と `git fsck --strict` が受理する
6. kGit の clone を `git fsck` / `git status` が受理し、HEAD と log が一致する

## 差分 fuzz

`CliDifferentialFuzzInteropTest` は git と kGit に同じ乱数シードの操作列を与え、
各 step の後に次を比較します。

- `git` から見た HEAD、symbolic HEAD、全 refs、index stage、`status --porcelain`、
  作業ツリーの内容・実行ビット・symlink target
- `git rev-list --objects --all` で到達可能な object 集合（dangling object は除外）
- `.git/logs` 以下の reflog 全体（`gc` の期限切れを含む）と `ORIG_HEAD` / merge state
- kGit 自身の `status` / `log` / `diff` / `ls-files` / `show-ref` / `rev-parse` /
  `ls-tree` / `cat-file` / `rev-list --objects` の出力
- kGit が git の作ったリポジトリを読む逆方向の相互運用
- 最後に両リポジトリの `git fsck --strict`、双方向の `clone`

操作には空白・Unicode・glob メタ文字・先頭 `-` を含むパス、無効な branch/tag 名、
非 commit を指す branch/tag、壊れた/空の pathspec、`config --global` を含む設定変更、
merge/reset/checkout/gc の組み合わせが含まれます。

実行方法:

```sh
# 既定 (6 seeds × 30 steps)
./gradlew :kgit-cli:jvmTest --tests org.kgit.cli.CliDifferentialFuzzInteropTest

# 長時間キャンペーンの例 (100 seeds × 50 steps)。実施記録は 50 seeds × 40 steps
KGIT_FUZZ_SEEDS=100 KGIT_FUZZ_STEPS=50 \
  ./gradlew :kgit-cli:jvmTest --tests org.kgit.cli.CliDifferentialFuzzInteropTest

# 実施キャンペーンと同じ 50 seeds × 40 steps
KGIT_FUZZ_SEEDS=50 KGIT_FUZZ_STEPS=40 \
  ./gradlew :kgit-cli:jvmTest --tests org.kgit.cli.CliDifferentialFuzzInteropTest

# 失敗したシードだけ再実行 (KGIT_FUZZ_STEPS は実施時と合わせる)
KGIT_FUZZ_SEED=17 KGIT_FUZZ_STEPS=40 \
  ./gradlew :kgit-cli:jvmTest --tests org.kgit.cli.CliDifferentialFuzzInteropTest
```

テストは git 子プロセスの環境から継承した `GIT_*` をすべて削除し、`HOME`、
`XDG_CONFIG_HOME`、`GIT_CONFIG_GLOBAL` を一時ディレクトリに固定します。
`GIT_CONFIG_NOSYSTEM=1` を常に設定し、`GIT_CONFIG_SYSTEM` は使いません。kGit 側も
同じ環境マップを渡すため、`config --global` を含む fuzz が実ユーザーの
`~/.gitconfig` や `/etc/gitconfig` を変更することはありません。実行前に隔離パスを
検証し、外に出た場合はテストを失敗させます。

## 既知の差分・制限

- **ネットワーク**: `file://` / `file://localhost` のローカル transport に対応します。
  HTTP / HTTPS / SSH / git:// の network transport はありません。
- **SHA-256**: SHA-1 前提です。`extensions.objectFormat=sha256` は拒否します。
- **index**: v2 / v3 / v4 を読み書きします。split index (`link`) と
  sparse index は未対応です。
- **pack の読み込み**: `multi-pack-index` の内容は読みません (存在しても無視します)。
  `.rev`、`.bitmap`、`.keep`、cruft pack の `*.mtimes` も無視します。alternates は
  loose / pack とも読みます。
- **pack の書き出し**: delta を作らず、pack 全体をメモリ上で組み立てます。単一 pack が
  `kgit.maxPackSizeBytes` (既定 1 GiB) を超える場合は自動分割せずエラーになります。
  古い pack は削除しないため、到達不能オブジェクトが残る場合があります。
  pack の変更検出は `objects/pack` のファイル名・サイズ・mtime のスナップショットに
  基づき、同じサイズと mtime のまま差し替えた pack は開き直すまで古い index / pack を
  使い続けることがあります。registry の refresh はロックで直列化します。
- **loose object の mode**: kGit は `hash-object` に限らず、commit / clone / merge など
  リポジトリが loose object を書き込むすべての経路で 0644 相当の loose file を作ります
  （実際の mode はバックエンドと umask の影響を受けます）。git の 0444 とは異なり、
  共有 clone / hardlink 保護の観点では git の方が厳密です。
- **マージ**: 単一 merge base のみです。criss-cross の recursive merge base、
  file/directory conflict、gitattributes merge driver は未対応です。非衝突の
  octopus merge（3 個以上の head）は `--no-ff` / `--no-commit` / `--squash` /
  親の縮約に対応します。2 head の conflict は git と同じく MERGE_HEAD /
  MERGE_MSG / 3-stage index と worktree marker を残し、`commit` / `merge --continue` /
  `merge --abort` で再開・中止できます。3 head 以上で conflict した場合は git と
  同様に state を残さず exit 2 で中止します。conflict marker のラベルは git の
  一時ファイル名ではなく `HEAD` / ブランチ名を使います。
  rename は exact blob と類似度 50% 以上の基本検出で、rename/rename・rename/delete・
  rename/add は変更前に拒否します。diff / status は exact rename と similarity
  rename を検出します。型が分岐した conflict（regular file / symlink / gitlink の
  組み合わせ）は ours を作業ツリーと index に残します。`merge --abort` は hard reset
  ではなく `reset --merge` 相当で、merge に関与した path だけを ORIG_HEAD から復元し、
  非関与 path の unstaged 編集は保持します。関与 path が untracked file を含む
  directory に置き換わっている場合は Git と同様に abort を拒否します。
- **改行・属性**: `core.autocrlf`（true / input / false）と `.gitattributes` の
  `text` / `-text` / `text=auto` / `eol` / `binary` / `diff` / `-diff` / `merge` /
  `-merge` に対応します。`text=auto` は明示 `eol` があっても NUL を含むバイナリを
  変換対象外にします。`$GIT_DIR/info/attributes` は `.gitattributes` より優先して
  読み込み、パターンは WildMatch と C-quoted 形式に対応します。`filter` /
  `working-tree-encoding` / `ident` とユーザー定義 `[attr]` マクロは未実装のため、
  選択されたパスの clean / smudge を **fail-closed** に拒否し、生データを黙って
  保存しません。`core.safecrlf` は未対応です。
- **大文字小文字**: `core.ignorecase` に対応します。`core.precomposeunicode` の
  NFC/NFD 正規化は未対応です。
- **pathspec**: 末尾 `/` はリテラルなディレクトリ prefix として扱い、wildcard を展開しません。バックスラッシュは wildcard のエスケープとして処理し、通常文字の前ではリテラルなファイル名文字として扱います。`:(top)` / `:(glob)` / `:!` などの magic は未対応です。
- **パス**: 非 UTF-8 の作業ツリーパスは制限付きです。index / tree 内の raw bytes は
  保持し、`ls-files` は raw bytes のまま出力して `-z`・クォート表示・相対化もバイト単位で
  行います。`status --porcelain=v2`、v1 rename の oldPath、`diff`、`log --graph -p` の
  diff 出力も tracked の raw `ByteArray` パスを保持しますが、未追跡ファイルの非 UTF-8
  作業ツリーパスは core の `StatusEntry` / `WorkingTree` が String 経由のため引き続き
  未対応で、作業ツリー操作は `FileStore` の String パスも経由するため invalid UTF-8 の
  ファイル名を `status` / untracked の `ls-files` で忠実に区別できません。
  checkout / reset / merge は UTF-8 往復できない名前やデコード後の衝突を変更前に拒否します。
  symlink target は JVM / Wasm では raw bytes を保持しますが、Okio (JS / Native) は
  String 制約があります。POSIX の Okio は raw の `readlink` / `symlink` を使うため
  `dir/`・`./a`・`a//b`・`../d` のような表記はそのまま往復しますが、invalid UTF-8 target は
  保持できません。
- **shallow**: `.git/shallow` の読み込みと shallow source の clone に対応します。
  `clone --depth` / `--single-branch` で新しい shallow clone を作る機能はありません。
- **linked worktree**: `add` / `list`（`-v` / `--verbose` を含む）/ `remove` / `move` /
  `repair` / `prune` / `lock` / `unlock` に対応します。`extensions.worktreeConfig` と
  `config --worktree` による per-worktree config にも対応します。同一 branch は複数の
  worktree で同時に checkout できず、branch の作成・rename・削除は worktree 所有権を
  検査します。HEAD / index / logs / ORIG_HEAD / COMMIT_EDITMSG と `.lock` ファイルは
  per-worktree、objects / refs / common config は common directory に解決し、
  `rev-parse --git-common-dir` が common directory を返します。
- **CLI**: コミットメッセージの対話的エディタは起動しません。`-m` / `-F` /
  `--no-edit` が必要です。`merge --continue` は `MERGE_MSG` から先頭 `#` の行を
  strip して使い、エディタを起動しません。明示的な `commit` は `MERGE_MSG` の
  `# Conflicts:` 行もそのままコミットメッセージに使います（git 2.56.1 と一致）。
  binary patch は未対応です。
- **count-objects**: loose の `size` は論理ファイルサイズの合計で、git の割り当て
  ブロック数とは一致しないことがあります。
- **verify-pack**: delta entry の `size` 列は、git が delta データのサイズを出すのに対し、
  kGit は解決後のオブジェクトサイズを出します。
- **update-ref --stdin**: `start` から `commit` までを 1 トランザクションとし、
  `commit` されないまま EOF に到達した変更は破棄します。`prepare` は検証のみ、
  `commit` で再検証して適用、`abort` で破棄します（`prepare` から `commit` までの
  間に ref ロックを保持し続けるわけではありません）。
- **reflog**: 書き込み、`core.logAllRefUpdates`、`reflog expire`（`--all` と位置引数の
  ref 指定）、`reflog delete`、`merge --continue` 後の再利用、`gc` による期限切れ
  (`gc.reflogExpire` / `gc.reflogExpireUnreachable`) に対応します。`gc` の reflog
  書き換えは pack 検証後に `<log>.lock` を取得して行います。期限値は `never` / `now` /
  `<n> <unit>` 形式に対応し、絶対日付や approxidate の全構文は未対応です。fuzz では
  到達不能 object の prune だけを止めるため `gc.pruneExpire=never` を隔離 global
  config に設定します。
- **AUTO_MERGE**: 競合した 2 head merge / `--no-commit` の有効な merge state に加え、
  非 fast-forward の clean な `--squash` と、3-way merge がローカル変更で拒否された
  ときに git と同じツリーを残します。fast-forward の `--squash` は `SQUASH_MSG` のみを
  書き、`AUTO_MERGE` を書きません（git 2.56.1 と一致）。
- **empty tree**: git が空 tree object を保存せずに commit から参照する場合でも、
  kGit は既知の空 tree (`4b825dc...`) を合成して読みます。
- **checkout / reset / merge の原子性**: ref と reflog のロック、期待値検証、失敗時の
  ロールバックは行いますが、複数ファイルの rename を 1 つの原子操作にはできません。
  ref 公開失敗時の index / 作業ツリー復元は、プロセスが動作している間の失敗に対する
  保証です。ref 公開失敗から rollback 完了までの間に別プロセスが index / 作業ツリーを
  変更した場合、その変更はスナップショット復元で上書きされます。プロセス crash 時の
  復旧は上記の crash window の範囲に限られます。
- **`gc --prune` / `--prune=<value>`**: 未対応です。安全な並行 prune を保証できないため、
  リポジトリを変更せず、指定値（`now` など）を含むエラーで exit 128 を返して拒否します。
  通常の `gc` も到達不能な loose object を削除しません。
- **clone**: ローカルパスのみです。`--depth`、`--single-branch`、
  `--shared`、`--mirror`、`-o` は未対応です。CLI は一時ディレクトリを排他的に所有し、失敗時は
  そのディレクトリだけを削除します。コア `CloneService` は既定で宛先を所有せず、
  失敗時に部分的な内容を残して報告します。SIGKILL 時は一時ディレクトリが残る可能性が
  あります。
- **固定の内部上限**: `MergeBase` は 1 回の ancestry walk の深さと generation 計算の
  node 数を 100,000 に制限し、超えると `IllegalStateException` にします。`Reachability`
  は既定 10,000,000 object を上限とし（反復 walk で別の深さ上限は持ちません）、
  `TreeFlattener` は深さ 4096・path 4096 bytes・entry 1,000,000 が上限です。tag を
  commit まで peel する深さは 64、symbolic ref 解決は最大 5 ref（4 hop + 直接 ref）で、
  超えた symbolic ref は Git と同様に dangling として解決しません。
  `objects/info/alternates` は深さ 5・ファイル 1 MiB が上限です。これらは固定値で
  `kgit.*` から変更できません。
- **固定上限と設定可能上限**: `kgit.*` の既定上限はオブジェクト 256 MiB
  (`kgit.maxObjectSizeBytes`)、idx 1 GiB (`kgit.maxIndexSizeBytes`)、delta 深さ 4095
  (`kgit.maxDeltaDepth`)、1 オブジェクト解決あたりの累積展開量 1 GiB
  (`kgit.maxCumulativeDeltaBytes`)、書き出す単一 pack 1 GiB (`kgit.maxPackSizeBytes`)、
  1 pack のオブジェクト数 2^31-1 (`kgit.maxPackObjects`) です。これらは repository
  config の `[kgit]` セクション、または `RepositoryLimits` を `Repository` /
  `JvmRepository` の factory に渡して変更できます。上限を超える entry は
  `CorruptPackException` などの明示的なエラーとして拒否し、無制限の allocation は
  行いません。
- **未実装コマンド**: `pull`、`stash`、
  `submodule`、`blame`、
  `grep`、`archive`、`apply`、`format-patch`、`cherry-pick`、`revert`、`rebase`、
  `bisect`、`sparse-checkout` などはありません。`diff-tree` / `read-tree` /
  `update-index` などの plumbing もありません。
- **`init` の既定ブランチ**: `init.defaultBranch` 未設定時の既定ブランチは git と異なり
  **意図的に `main`** です。detached source の clone が同一 commit の候補 branch を
  選ぶときは git clone と同じく `init.defaultBranch` 未設定時に `master` を優先します。
- **環境変数**: `GIT_DIR` / `GIT_WORK_TREE` / `GIT_INDEX_FILE` / `--work-tree` は
  未対応です。スクリプトは通常の cwd と `.git/config` を使ってください。
- **プラットフォーム**: JS / Native / Wasm の CLI は JVM と同じコマンド実装を
  使いますが、ファイルシステムの差分は残ります。Okio が返さないメタデータ (作成時刻
  など) は 0 として扱い、最終更新時刻とサイズはバックエンドが返す場合だけ実値に
  なります。実行ビットはプラットフォーム別ヘルパーで処理し、MinGW では実行ビットなし・
  symlink は権限依存です。`NioFileStore`、`OkioFileStore`、`WasmNodeFileStore` の
  symlink 検査は「検査してから操作する」方式で、検査とファイル操作の間に親を
  差し替える TOCTOU の窓が残ります（POSIX の `openat(2)` / `O_NOFOLLOW` 相当を
  共通 API に持ち込んでいないため）。
- **ホスト境界**: JVM / JS / Native / Wasm の各 `CliHost` は `readHostFile`、
  `homeDirectory`、`xdgConfigHome`、`systemConfigPath`、`isWindows` を提供し、
  `Repository.externalFileReader` / `xdgConfigHome` / `isWindows` に接続します。
  JVM に限らず system / global config の `include.path` / `includeIf`、絶対パスの
  `core.excludesFile`、XDG の ignore file を解決します。
- **パスと名前**: POSIX ではバックスラッシュを通常のファイル名文字として扱い、
  Okio は `\` を含むパスを raw platform 呼び出しで処理します。Windows では leading `\`・
  UNC・drive-relative パスを `FileStorePaths` で拒否し、`HostPath` / linked worktree /
  alternates / Okio の UNC server/share root は保持します。
- **未対応の ref**: lowercase one-level root ref は ref として扱いません。`refs/replace/*`
  による object 置換と `info/grafts` による履歴改変も未対応です。
- **未対応の展開**: `core.excludesFile` と config include の `~user` 展開は未対応です
  （`~` と `~/...` のみ対応）。
- **Wasm**: wasmJs/Node の CLI は動作しますが Node.js 専用で、Node.js 24 以降が必須です
  （`process.getBuiltinModule` を使用）。ブラウザ / WASI では動作せず、Node の
  `fs` / `os` / `process` が必要です。Windows では実行ビットが常に false、symlink は
  Node の権限・設定に依存します。
- **未対応の主なオプション**: 現行 CLI のパーサは次のオプションを拒否します。
  - `branch`: `--contains` / `--merged` / `--no-merged` / `--points-at` / `--sort` /
    `--track` / `-t` / `--set-upstream-to` / `--unset-upstream` / `--copy` /
    `--edit-description` / `--ignore-case`
  - `merge`: `-s` / `-X` / `--strategy`、`--edit` / `--log` / `--stat` / `--summary` /
    `--quiet` / `--verbose` / `--autostash` / `--allow-unrelated-histories` / `--file`
  - `commit`: `-c` / `-C` / `--squash` / `--fixup` / `--dry-run` / `--short` /
    `--branch` / `--porcelain` / `--status` / `--cleanup` / `--signoff` / `-S` /
    `--gpg-sign` / `--pathspec-from-file`（`--reset-author` のエラーメッセージには
    git 同様に `-C` / `-c` の文言が含まれますが、これらのオプション自体は未対応です）
  - `rev-parse`: `--symbolic` / `--symbolic-full-name` / `--revs-only` / `--default` /
    `--prefix` / `--path-format`、index の `:path`、`^{/regex}`
  - `log`: `--follow` / `--reverse` / `--topo-order` / `--author` / `--committer` /
    `--grep` / `--since` / `--until` / `--merges` / `--no-merges` / `--decorate` /
    `--boundary` / `--left-right` / `--color`（`--reverse` / `--topo-order` /
    `--merges` / `--no-merges` / `--boundary` は `rev-list` では対応します）
  - `diff`: `--check` / `--numstat` / `--shortstat` / `--summary` / `--word-diff` /
    `--ignore-space-*` / `--relative` / `--no-index` / `--submodule` / `--find-copies` /
    `--binary` / `--raw` / `--output`
- **ヒント**: ユーザー向けヒントは kGit 側の実装済みコマンドのみを示します。
  upstream 消失時の `status` や `worktree add` の不正な branch 名では、未実装の
  オプションやコマンドを案内しません。
- **ライセンス**: 本プロジェクトは Apache License 2.0（`LICENSE`）の下で公開されて
  います。README の記載と一致しています。

## テスト数 (参考)

最終計測日: 2026-12-30（JST）。Batch 4 統合後のフル検証で、以下の各ターゲットは
failures=0 / errors=0 / skipped=0 でした。

| ターゲット | テスト数 |
| --- | ---: |
| core JVM | 1056 |
| core JS (Node.js) | 897 |
| core WasmJs (Node.js) | 897 |
| core macOS Arm64 | 900 |
| CLI JVM | 443 |
| CLI JS (Node.js) | 24 |
| CLI WasmJs (Node.js) | 30 |
| CLI macOS Arm64 | 20 |

2026-12-30 の検証では、`scripts/interop-smoke.sh` と
`scripts/interop-smoke-multiplatform.sh`（JVM、macOS Arm64、JS/Node、Wasm/Node）が
全項目通過しました。Linux / MinGW 向けには `kgit-core:compileKotlinLinuxX64` /
`kgit-core:compileKotlinMingwX64` / `kgit-cli:compileTestKotlinLinuxX64` /
`kgit-cli:compileTestKotlinMingwX64` / `kgit-cli:linkDebugExecutableMingwX64` が成功しましたが、
Linux / MinGW のランタイム実行はこの環境では未実施です（実行テストは CI の ubuntu-latest /
windows-latest で行う構成です）。JS / Native / Wasm のテストには、FileStore の契約、
`.git` ファイル探索、パス正規化、CLI スモーク、Wasm の executable / symlink staging と
バイナリ入出力が含まれます。
