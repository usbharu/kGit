# kGit

kGit は Pure Kotlin / Kotlin Multiplatform で書かれた Git 互換実装です。JVM / JS /
Wasm / Native で共通のコアと CLI コマンドロジックを持ち、Git のオブジェクト・ref・
index・pack 形式を直接読み書きします。CLI は JVM、Node.js (JS と wasmJs)、macOS /
Linux / MinGW の Native 実行ファイルとして動作します。jGit と同じ層構造 (Repository / ObjectDatabase / RefDatabase /
DirCache / RevWalk / Diff / Pack) を参考にしていますが、実装は Git の形式仕様と
実際の挙動をもとにした独自実装です。jGit / Eclipse のソースコードはコピーして
いません。

> 開発版 0.1.0。バージョンは `org.kgit.VERSION` (Gradle project version と一致) です。ロードマップは
> [docs/ROADMAP.md](docs/ROADMAP.md)、設計は
> [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)、git との互換性と破壊的操作の
> crash window は [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md) を参照してください。

## 主な機能

- **オブジェクトデータベース**: loose object の読み書き、pack v2/v3 の読み込み
  (ofs-delta / ref-delta、pack 間 delta、深さ・累積展開量の上限)、idx v1/v2 の
  読み込み、pack / idx v2 の書き出し (非 delta)、任意名の pack / idx、壊れた pack の
  隔離、`objects/info/alternates`、shallow 境界
- **refs**: loose ref、`packed-refs`、シンボリック `HEAD`、one-level / pseudo-ref、
  reflog の追記と `core.logAllRefUpdates`、`reflog expire` / `reflog delete`、
  ロックファイルによる更新、linked worktree 間の branch 所有権検査
- **index**: dircache v2/v3/v4 の読み書き（v4 の varint prefix compression を含む）、
  拡張の保持、stage エントリ、チェックサム検証、skip-worktree / assume-unchanged、
  intent-to-add
- **作業ツリー**: `status`、`add`、`rm`、`ls-files`、`.gitignore`、実行ビット・
  symlink・gitlink の保持、`core.ignorecase`、`core.autocrlf` / `.gitattributes`、
  FIFO / socket の安全な無視
- **設定**: `config` の get / set / unset / list / rename-section / remove-section と
  subcommand 形式（`config get` 等）、`--local` / `--global` / `--system` / `--worktree` /
  `--file`、`include.path` / `includeIf` の inline 展開、global options の `-c` /
  `GIT_CONFIG_COUNT` / `-C` / `--git-dir` / `--no-pager`
- **コミット履歴**: `commit`、`commit-tree`、`log`（`--graph` を含む）、`rev-list`、
  `rev-parse`、`^` / `~n` / `^{}` / `A..B` / `A...B` / `HEAD@{n}` などのリビジョン構文、
  `diff` / `show`、`ls-tree`、`for-each-ref`、`describe`
- **ブランチ操作**: `branch`、`checkout`、`switch`、`reset`、`tag`
- **マージ**: fast-forward、3-way merge、conflict marker と index stage、
  `merge.conflictStyle` (merge / diff3 / zdiff3)、`merge --abort` / `--quit` /
  `--continue`、`--no-commit`、`--squash`、`merge.ff`、非衝突の octopus merge、
  rename の基本検出と危険ケースの fail-closed
- **linked worktree**: `worktree add` / `list`（`-v` を含む）/ `remove` / `move` /
  `repair` / `prune` / `lock` / `unlock`、per-worktree config (`config --worktree`)
- **保守**: `gc`（pack 検証後の reflog 期限切れを含む）、`fsck`、`clean`、
  `count-objects`、`verify-pack`
- **転送**: ローカルパス / `file://` URL の `clone`（通常 / bare / shallow source）、
  `fetch`、`push`、`remote`。fetch / push は checked out な branch を保護する
- **マルチプラットフォーム CLI**: JVM、JS (Node.js)、WasmJs (Node.js)、macOS Arm64、
  Linux x64、MinGW x64

## 破壊的操作の安全性

checkout / reset / merge は、HEAD または branch の ref ロックと reflog ロックを
作業ツリー更新より先に取得し、期待する旧値を検証します。ロック競合や並行変更は
index / 作業ツリーを変更する前に失敗します。ref の公開に失敗した場合は、操作前の
index ファイルを byte 単位で、作業ツリーを内容・symlink の target・実行ビット単位で
復元します。復元対象には、操作前の staged 変更、unstaged 変更、強制 checkout / hard
reset で上書き・削除されるファイルや untracked ファイルが含まれます。復元にも失敗した
場合は、元のエラーと復元エラーを合わせて報告し、成功を報告しません。
conflict / `--no-commit` merge は `ORIG_HEAD` などの merge state を conflict の
作業ツリー公開より先に確定します。tree / index に `.git` コンポーネントを含む
パスがある場合、checkout / reset / merge / clone は書き込み前に拒否します。空の
pathspec と、ファイルに一致する末尾 `/` の pathspec も拒否します。`rm` は作業ツリー
削除に失敗した場合に index を変更しません。skip-worktree のパスは checkout / reset で
materialize せず、フラグを保持します。

`gc` は到達可能なオブジェクトを pack し、pack 済みになった loose object だけを
削除します。到達不能な loose object は削除しません。`gc --prune` / `gc --prune=<value>` は
指定値（`now` や相対時刻など）に関わらず、安全な並行 prune を保証できないため、
リポジトリを変更せずに exit 128 で拒否します。

CLI の `clone` は常に宛先の兄弟ディレクトリに一時ディレクトリを作り、その中だけで
clone を組み立てます。失敗時に削除するのはこの一時ディレクトリだけです。コアの
`CloneService` は既定で宛先を所有せず、失敗時に部分的な内容を残して報告します。
`ownsDestination = true` は、呼び出し元が宛先を排他的に所有している場合にだけ使用
できます。

プロセス強制終了時など、複数ファイルの公開境界をまたぐ crash window は残ります。
詳細と既知の制限は [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md) を参照してください。

## 対応コマンド

CLI の実行ファイル名は `kgit-cli` です。以下のコマンドはすべて `-h` / `--help` に
対応しています。

| コマンド | 説明 |
| --- | --- |
| `init` | 空のリポジトリを作成する（既定ブランチは `main`） |
| `config` | リポジトリ・グローバル・システム・worktree の設定を読み書きする（subcommand 形式を含む） |
| `hash-object` | オブジェクト ID を計算し、必要ならオブジェクトを保存する |
| `cat-file` | オブジェクトの型・サイズ・内容を表示する (`--batch` 系を含む) |
| `rev-parse` | リビジョンを解決し、リポジトリのパス情報を表示する |
| `rev-list` | コミットとオブジェクトを列挙する |
| `ls-tree` | tree オブジェクトの内容を表示する |
| `update-ref` | ref を作成・更新・削除する（`--stdin` 対応） |
| `symbolic-ref` | シンボリック ref を読み書き・削除する |
| `show-ref` | ref とオブジェクト ID を一覧表示する |
| `write-tree` | 現在の index から tree オブジェクトを作成する |
| `commit-tree` | tree から commit オブジェクトを作成する |
| `add` | ファイル内容を index に追加する |
| `rm` | 作業ツリーと index からファイルを削除する |
| `ls-files` | index と作業ツリーのパスを表示する |
| `status` | 作業ツリーの状態を表示する |
| `commit` | stage された変更をコミットする |
| `log` | コミット履歴を表示する |
| `diff` | コミット・index・作業ツリー間の差分を表示する |
| `show` | コミットとその差分を表示する |
| `branch` | ブランチを一覧表示・作成・削除する |
| `checkout` | ブランチを切り替え、作業ツリーファイルを復元する |
| `switch` | ブランチを切り替える |
| `reset` | HEAD・index・作業ツリーをリセットする |
| `merge` | 別のブランチを現在のブランチにマージする |
| `tag` | タグを作成・一覧表示・削除する |
| `gc` | 到達可能なオブジェクトを pack し、pack 済みの loose object を削除する |
| `count-objects` | オブジェクトデータベースの統計を表示する |
| `verify-pack` | pack index と pack ファイルを検証する |
| `clone` | ローカルパスからリポジトリを clone する |
| `reflog` | reflog を表示・削除・期限切れ処理する（`expire` は `--all` と ref 指定に対応） |
| `remote` | remote の一覧・追加・削除・rename・URL 操作・prune・set-head・set-branches を行う |
| `fetch` | ローカルの remote から branch / tag を取得する（checked out な branch を保護） |
| `push` | ローカルの remote に branch / tag を送る（checked out な branch を保護） |
| `worktree` | linked worktree を追加・一覧・削除・移動・修復・prune・lock する |
| `for-each-ref` | ref を指定形式で一覧表示する |
| `clean` | 未追跡ファイルやディレクトリを削除する |
| `describe` | コミットを直近の tag で説明する |
| `fsck` | object / ref / index の整合性を検証する |
| `help` | トップレベルまたはコマンドのヘルプを表示する |

## クイックスタート

```sh
./gradlew :kgit-cli-launcher:installDist
export PATH="$PWD/kgit-cli-launcher/build/install/kgit-cli/bin:$PATH"

mkdir demo && cd demo
kgit-cli init
git config user.name "Your Name"       # kGit は標準の user.name / user.email を読む
git config user.email "you@example.com"

echo hello > hello.txt
kgit-cli add .
kgit-cli commit -m "initial commit"
kgit-cli log --oneline

kgit-cli branch feature
kgit-cli switch feature
echo world >> hello.txt
kgit-cli add .
kgit-cli commit -m "add world"
kgit-cli switch main
kgit-cli merge feature
kgit-cli gc

cd ..
kgit-cli clone demo demo-clone
```

`kgit-cli init` は `init.defaultBranch` が未設定のとき、既定ブランチを意図的に
`main` にします（`--initial-branch` または `init.defaultBranch` で変更できます）。
`kgit-cli help <command>` は `<command> --help` と同じ内容を表示します。
`git` が使える環境では、kGit が作ったリポジトリをそのまま `git status` /
`git log` / `git fsck` で確認できます。

## ライブラリとして使う

コア API は `kgit-core` の commonMain にあり、JVM / JS / Wasm / Native で共通です。
CLI のコマンド実装も `kgit-cli` の commonMain にあり、環境変数・標準入出力・
ファイルシステム・時刻・リポジトリの開閉だけを `CliHost` 境界に分離しています。
ホスト実装は JVM (`JvmCliHost`)、Node.js の JS (`JsCliHost`) と wasmJs
(`WasmCliHost`)、Native (`NativeCliHost`) の 4 つです。wasmJs は Node の `fs` を
`process.getBuiltinModule` 経由で同期的に呼び出す専用バックエンド
(`WasmNodeFileStore`) を持ち、Node.js 24 以降が必須です。ブラウザや WASI では動作
しません。テストや任意のプラットフォームでは `MemoryFileStore` を `Repository` に
渡せます。

```kotlin
import org.kgit.core.ObjectType
import org.kgit.core.diff.DiffService
import org.kgit.core.repo.JvmRepository
import org.kgit.core.repo.Repository
import org.kgit.core.revwalk.RevisionParser
import java.nio.file.Path

fun main() {
    // 新規作成。既存リポジトリは JvmRepository.open(path) で開く。
    JvmRepository.init(Path.of("demo"))
    val repository: Repository = JvmRepository.open(Path.of("demo"))

    val blob = repository.objectDatabase.insert(
        ObjectType.BLOB,
        "hello\n".encodeToByteArray()
    )
    println("blob: ${blob.name()}")

    // RefDatabase: HEAD や refs/heads/* の解決。
    println("HEAD: ${repository.refDatabase.resolve("HEAD")?.name()}")

    // DirCacheFile: index v2/v3/v4 の読み書き。
    println("index entries: ${repository.indexFile.read().entries.size}")

    // RevisionParser / DiffService: リビジョン解決と差分。
    val head = repository.headCommitId() ?: return
    val parser = RevisionParser(repository)
    val commit = parser.resolveCommit("HEAD")
    val entries = DiffService(repository).commitToParent(commit)
    println("HEAD $head changes ${entries.size} path(s)")
}
```

## プラットフォーム

| ターゲット | コア | CLI | 永続化 | この環境でのテスト |
| --- | --- | --- | --- | --- |
| JVM | 対応 | 対応 (`JvmCliHost`) | `NioFileStore` (`java.nio.file`) | `jvmTest` 実行済み |
| JS (Node.js) | 対応 | 対応 (`JsCliHost`) | `OkioFileStore` + `NodeJsFileSystem` | `jsTest` / JS 実行ファイル実行済み |
| WasmJs (Node.js) | 対応 | 対応 (`WasmCliHost`) | `WasmNodeFileStore` (Node `fs` interop) | `wasmJsTest` / Wasm 実行ファイル実行済み（Node.js 24 以降が必須） |
| macOS Arm64 | 対応 | 対応 (`NativeCliHost`) | `OkioFileStore` + `FileSystem.SYSTEM` | `macosArm64Test` / 実行ファイル実行済み |
| Linux x64 | 対応 | 対応 (`NativeCliHost`) | `OkioFileStore` + `FileSystem.SYSTEM` | CI の `linuxX64Test` で実行 (macOS ではクロスコンパイルと link を確認) |
| MinGW x64 | 対応 | 対応 (`NativeCliHost`) | `OkioFileStore` + `FileSystem.SYSTEM` | CI の `mingwX64Test` で実行。実行ビットと symlink は Windows の制限に従う |

CLI のコマンドロジックは `kgit-cli` の commonMain にあり、JVM の `kgit-cli-launcher` は
`installDist` 用の起動スクリプトだけを持つ小さなランチャーです。JS / Wasm / Native の
実行ファイルは `kgit-cli` から直接生成します。Wasm 実行ファイルは Node.js 専用で、
`process.getBuiltinModule('fs')` / `('path')` を使うため Node.js 24 以降が必須です。
ブラウザ、WASI、Deno / Bun は対象外です。

### 実行ファイルの場所

```sh
# JVM (インストール済みランチャー)
./gradlew :kgit-cli-launcher:installDist
kgit-cli-launcher/build/install/kgit-cli/bin/kgit-cli

# macOS Arm64 / Linux x64 / MinGW x64
./gradlew :kgit-cli:linkDebugExecutableMacosArm64
kgit-cli/build/bin/macosArm64/debugExecutable/kgit-cli.kexe

./gradlew :kgit-cli:linkDebugExecutableLinuxX64
kgit-cli/build/bin/linuxX64/debugExecutable/kgit-cli.kexe

./gradlew :kgit-cli:linkDebugExecutableMingwX64
kgit-cli/build/bin/mingwX64/debugExecutable/kgit-cli.exe

# JS (Node.js)
./gradlew :kgit-cli:jsDevelopmentExecutableCompileSync
node kgit-cli/build/compileSync/js/main/developmentExecutable/kotlin/kgit-kgit-cli.js --help

# Wasm (Node.js)
./gradlew :kgit-cli:wasmJsDevelopmentExecutableCompileSync
node kgit-cli/build/compileSync/wasmJs/main/developmentExecutable/kotlin/kgit-kgit-cli.mjs --help

# Gradle の実行タスク (既定で --version を実行)
./gradlew :kgit-cli:wasmJsNodeDevelopmentRun
```

Wasm 実行ファイルは `.mjs` と `.wasm`、import object などの補助ファイルで構成されます。
同じ `kotlin/` ディレクトリを保ったまま Node で起動してください。`process.exit` の前に
`fs.writeSync(1/2, Buffer)` で出力を書き切るため、パイプやリダイレクトでもバイナリ
出力が欠けません。`wasmJsNodeDevelopmentRun` は CLI 引数を渡せないため、任意の
コマンドは生成された `.mjs` を直接 `node` で起動します。

Native 実行ファイルは自己完結した `.kexe` / `.exe` です。JS 実行ファイルは同じ
`kotlin/` ディレクトリ内の依存 `.js` を `require` するため、ディレクトリごと配布して
ください。

## ビルドとテスト

```sh
# 全体ビルド
./gradlew build

# CLI の実行ファイルを生成
./gradlew :kgit-cli-launcher:installDist

# JVM のコアテストと CLI テスト
./gradlew :kgit-core:jvmTest :kgit-cli:jvmTest

# JS (Node.js)、macOS Native、Wasm/Node のホストテスト
./gradlew :kgit-cli:jsTest :kgit-cli:macosArm64Test :kgit-cli:wasmJsTest

# 全ターゲットのコンパイル (Wasm / Linux / MinGW を含む)
./gradlew :kgit-cli:compileKotlinJs :kgit-cli:compileKotlinWasmJs \
    :kgit-cli:compileKotlinMacosArm64 :kgit-cli:compileKotlinLinuxX64 \
    :kgit-cli:compileKotlinMingwX64

# コアの共通テスト
./gradlew :kgit-core:allTests
```

## 相互運用の検証

git 2.56.1 を基準に、次のような検証を行っています。

- kGit が初期化・作成したリポジトリを `git fsck --strict` が受理する
- JS / Wasm / Native の実行ファイルが作ったリポジトリも `git fsck --strict` と
  `git status --porcelain` を通過する
- kGit が書いた pack を `git verify-pack` と `git fsck` が受理する
- `git status --porcelain` が空になる (add / commit / checkout / merge 後)
- `git log --oneline` と `kgit-cli log --oneline` が一致する
- `git diff` と `kgit-cli diff` が代表ケースで一致する
- `git write-tree` / `git commit-tree` と同一のオブジェクト ID になる
- シード固定の差分 fuzz が、ランダムなファイル変更・refs・pathspec・config・
  merge/reset/checkout の各 step で HEAD / refs / index / 作業ツリー / 到達可能
  object と読み取りコマンド出力を git と比較する（通常実行の既定は 6 seeds × 30 steps、
  実施済みキャンペーンは 50 seeds × 40 steps）
- kGit の clone 結果を git が壊れていないと判定し、ref と作業ツリーを比較する

```sh
# 差分 fuzz (既定 6 seeds × 30 steps、環境変数で延長)
./gradlew :kgit-cli:jvmTest --tests org.kgit.cli.CliDifferentialFuzzInteropTest
# 長時間キャンペーンの例 (100 seeds × 50 steps)
KGIT_FUZZ_SEEDS=100 KGIT_FUZZ_STEPS=50 \
  ./gradlew :kgit-cli:jvmTest --tests org.kgit.cli.CliDifferentialFuzzInteropTest
# 実施済みキャンペーンと同じ 50 seeds × 40 steps
KGIT_FUZZ_SEEDS=50 KGIT_FUZZ_STEPS=40 \
  ./gradlew :kgit-cli:jvmTest --tests org.kgit.cli.CliDifferentialFuzzInteropTest
```

fuzz は git の `HOME` / `XDG_CONFIG_HOME` / `GIT_CONFIG_GLOBAL` を一時ディレクトリに
隔離し、`GIT_CONFIG_NOSYSTEM=1` を使うため、実ユーザーの git config を変更しません。

`scripts/interop-smoke.sh` は、ビルド済み CLI と git を使って
init → add → commit → log → diff → gc → clone を一通り検証します。
`scripts/interop-smoke-multiplatform.sh` は JVM / macOS Native / JS / Wasm の
4 バックエンドで同じ init → add → commit → status → git fsck を実行します。

```sh
./gradlew :kgit-cli-launcher:installDist
./scripts/interop-smoke.sh
# CLI の場所を変える場合
KGIT=/path/to/kgit-cli ./scripts/interop-smoke.sh

# 全 CLI バックエンド (JVM / macOS Native / JS / Wasm)
./gradlew :kgit-cli-launcher:installDist \
    :kgit-cli:linkDebugExecutableMacosArm64 \
    :kgit-cli:jsDevelopmentExecutableCompileSync \
    :kgit-cli:wasmJsDevelopmentExecutableCompileSync
./scripts/interop-smoke-multiplatform.sh
```

## 性能の目安

開発マシンでの概算です。保証値ではありません。

- 10,000 ファイルの `add`: 約 2.9 秒
- 10,000 ファイルの `status`: 約 0.5 秒

## 既知の制限

詳細と回避方法は [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md) を参照してください。

- HTTP / HTTPS / SSH / git:// の network transport は未対応。`clone` / `fetch` /
  `push` はローカルパスと `file://` URL に対応
- `refs/replace/*` による object 置換と `info/grafts` による履歴改変、lowercase
  one-level root ref は未対応
- `gc --prune` / `gc --prune=<value>` は未対応（指定値に関わらず拒否）。到達不能オブジェクトの
  削除は行わない
- `CloneService` の既定 (`ownsDestination = false`) は失敗時に宛先を削除しない。
  部分的な内容が残るため、呼び出し元が後始末する必要がある
- SHA-256 リポジトリは未対応 (SHA-1 前提)
- split index (`link` 拡張) は未対応
- `multi-pack-index` の内容、cruft pack、`.rev` / `.bitmap` / `.keep` は未対応
  (`objects/info/alternates` は読み込みに対応)
- criss-cross 履歴で merge base が複数ある場合は recursive merge base を作らず、
  明示的に拒否する
- file/directory conflict (`p` と `p/...`) は互換な index を構成できないため拒否する
- merge の rename 検出は exact blob と類似度 50% 以上の基本対応。rename/rename、
  rename/delete、rename/add は変更前に拒否する。diff / status は exact rename と
  similarity rename に対応する
- `gitattributes` の merge driver (`merge=...`)、`filter`、`working-tree-encoding`、
  `ident`、ユーザー定義 `[attr]` マクロ、`core.safecrlf` は未対応
  （`$GIT_DIR/info/attributes` は `.gitattributes` より優先して対応）
- `core.precomposeunicode` (NFC/NFD 正規化) は未対応
- 非 UTF-8 の作業ツリーパスは制限付き。index / tree 内の raw bytes は保持するが、
  作業ツリー操作では UTF-8 へ往復できない名前を拒否する。raw 非 UTF-8 symlink target は
  JVM / Wasm では保持するが、Okio (JS / Native) では制限がある
- pack ライタは delta を作らず、pack 全体をメモリ上で組み立てる。サイズ上限は
  `kgit.*` 設定または `RepositoryLimits` で変更できる
- shallow は読み込みと shallow source の clone に対応するが、`clone --depth` /
  `--single-branch` で新規 shallow clone を作る機能はない
- linked worktree は `add` / `list`（`-v` を含む）/ `remove` / `move` / `repair` /
  `prune` / `lock` / `unlock` に対応。`extensions.worktreeConfig` と
  `config --worktree` による per-worktree config、複数 worktree での同一 branch
  checkout 防止、per-worktree `.lock`、`rev-parse --git-common-dir` にも対応
- `init` の既定ブランチは `init.defaultBranch` 未設定時に意図的に `main`。
  clone の detached source は git clone と同じく `init.defaultBranch`
  （未設定時は `master`）を優先して候補 branch を選ぶ
- `update-ref --stdin` は `start` から `commit` までを 1 トランザクションとし、
  未 commit のまま EOF に到達した変更は破棄する。`prepare` は検証のみ、
  `abort` は破棄する
- octopus merge は非衝突の複数 head（`--squash` を含む）に対応。2 head の
  conflict は再開・中止でき、effective head が 3 個以上で conflict した場合は
  git 同様に state を残さず中止する。fast-forward の `--squash` は `SQUASH_MSG`
  のみを書き `AUTO_MERGE` を書かない（非 fast-forward と conflict は書く）
- コミットメッセージの対話的エディタは起動しない (`-m` / `-F` が必要)
- Wasm/Node の CLI ホストは Node.js 専用で、Node.js 24 以降が必須
  （`process.getBuiltinModule` を使用）。ブラウザや WASI では動作しない。
  実行ビットは Node の `chmod`、symlink は Node の `symlink` に依存し、Windows では
  実行ビットが常に false、symlink は権限・設定に依存する
- Wasm/Node の `WasmNodeFileStore` は絶対パス・`..`・NUL を拒否し、読み書き時に
  `realpath` でストアルート外へ出る symlink を拒否する。ただし JVM / Okio と同様に
  検査と操作の間の TOCTOU の窓は残る
- 全ホストは `externalFileReader` 経由で絶対パスの `core.excludesFile` と system /
  global config の include を読み、`~` 展開は `HOME` / `USERPROFILE` を使う
  （`~user` 展開は未対応）
- Windows (MinGW) では POSIX の実行ビットを設定できず、`isExecutable` は常に false。
  symlink の作成は Windows の権限・設定に依存する。MinGW の標準入出力は
  `_O_BINARY` でバイナリモードに切り替える
- JS / Native の `OkioFileStore` は Okio が公開しないメタデータ (作成時刻など) を
  0 として扱う。ファイルサイズと最終更新時刻は取得できる範囲で返す
- JS / Native の symlink 検査も「検査してから操作する」方式のため、TOCTOU の窓は
  JVM と同様に残る。POSIX の Okio は raw の `readlink` / `symlink` で symlink
  target の表記を保持するが、invalid UTF-8 target は String 境界の制約を受ける

## 実装とライセンス

kGit は Git のオブジェクト形式・ref 形式・index 形式・pack 形式と、git CLI の
観測可能な挙動をもとに書かれた独自実装です。jGit は層構造の参考にしているだけで、
ソースコードのコピーはありません。

本プロジェクトは [Apache License 2.0](LICENSE) の下で公開されています。
開発版 0.1.0 として公開しています。バージョン文字列は Gradle の project version と
`org.kgit.VERSION` で一致させています。

## ドキュメント

- [docs/ROADMAP.md](docs/ROADMAP.md): ステージごとの実装範囲と受け入れ条件
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): 設計、データ形式、既知の制限の詳細
- [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md): git 2.56.1 との互換性と検証項目
