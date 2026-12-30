# kGit アーキテクチャ

kGit は jGit と同じ層構造を参考にした、Pure Kotlin の Kotlin Multiplatform 製 Git
実装である。実装は Git の形式仕様と観測可能な挙動をもとにした独自実装であり、
jGit / Eclipse のソースコードはコピーしていない。Git のリポジトリ形式・オブジェクト形式・
インデックス形式・パック形式に対する読み書きの互換性を
最優先し、まず JVM で git CLI との相互運用を検証する。コアと CLI のコマンド実装は
commonMain の共通コードで構成し、プラットフォーム固有機能は `CliHost` と
`expect`/`actual` の小さな境界に閉じ込める。CLI は JVM / JS(Node) / WasmJs(Node) /
macOS Arm64 / Linux x64 / MinGW x64 の実行ファイルを持つ。
互換性の検証範囲と既知の差分は [COMPATIBILITY.md](COMPATIBILITY.md) に記録する。

## モジュール

| モジュール | 内容 |
| --- | --- |
| `kgit-core` | 共通実装。オブジェクトモデル、ストレージ、refs、index、revwalk、diff、merge、pack |
| `kgit-cli` | Kotlin Multiplatform 製 CLI コア。コマンド実装は `commonMain`、JVM / JS / Native ホストと実行ファイルを提供 |
| `kgit-cli-launcher` | JVM ホストを起動する `application` ランチャー。`installDist` を提供 |

`kgit-core` は JVM / JS(IR) / WasmJs / macOS Arm64 / Linux x64 / MinGW x64 の
6 ターゲットを宣言する。ファイルシステムに依存するリポジトリ操作は `FileStore` 抽象を介し、
JVM では `java.nio.file`、JS / Native では Okio、共通コードとテストではメモリ実装を使う。

## CLI のホスト境界

CLI のコマンド解析・help・終了コード・diff / merge / clone の手順はすべて
`kgit-cli` の commonMain にある。プラットフォーム固有の処理は
`org.kgit.cli.host.CliHost` に閉じ込める。

| 境界 | 内容 |
| --- | --- |
| `CliHost` | 環境変数、標準入力の全読み、バイナリ安全な stdout / stderr、パス解決・正規化・親・ファイル名・存在判定・一覧・読み書き・一時ディレクトリ・atomic move・再帰削除 |
| `CliOutput` | 生バイトとテキストを区別せずそのまま書く出力シンク。`-z` や blob 出力を変換しない |
| 時刻 | `currentEpochSeconds()` と `currentOffsetMinutes()` |
| リポジトリ | `openRepository` / `openRepositoryAt` / `initRepository` / `attachRepositoryHooks` / `gitDirPath` / `workTreePath` |
| `RootedFileStore` | ルートをホストパス文字列でも公開する `FileStore`。`NioFileStore`、`OkioFileStore`、`WasmNodeFileStore` が実装する |

CLI はパスをホストが返す不透明な文字列として扱い、比較・相対化・親子判定も
`CliHost` 経由で行う。commonMain に `java.*` は置かない。

### ホスト実装

| ホスト | ターゲット | パス | ファイルシステム | 標準入出力 | 時刻・タイムゾーン |
| --- | --- | --- | --- | --- | --- |
| `JvmCliHost` | JVM | `java.nio.file.Path` | `NioFileStore` | `System.in/out/err` | `System.currentTimeMillis` / `TimeZone` |
| `JsCliHost` | JS (Node.js) | 共通 `HostPath` (POSIX / Windows) | `OkioFileStore` + `NodeJsFileSystem` | `fs.readFileSync(0)` / `fs.writeSync(1,2)` | `Date` |
| `NativeCliHost` | macOS / Linux / MinGW | 共通 `HostPath` | `OkioFileStore` + `FileSystem.SYSTEM` | POSIX `read(0)` / `fwrite` + `fflush` | `time` + `localtime` |
| `WasmCliHost` | wasmJs (Node.js) | 共通 `HostPath` (POSIX / Windows) | `WasmNodeFileStore` + Node `fs` interop | `fs.readFileSync(0)` / `fs.writeSync(1,2)` | `Date` |

`kgit-cli-launcher` は `org.kgit.cli.main` を起動するだけで、コマンドロジックを持たない。
JS / Wasm / Native の `main` は `kgit-cli` 自身の `jsMain` / `wasmJsMain` /
`nativeMain` にあり、それぞれ `JsCliHost` / `WasmCliHost` / `NativeCliHost` を
構築して `runCli` を呼ぶ。Wasm の `main` は `process.exit` で終了コードを返し、
標準出力は `fs.writeSync` で書き切ってから終了する。

JVM 以外のリポジトリ探索は `org.kgit.core.repo.RepositoryLocator` と
`RepositoryPath` を使う。`OkioRepositoryPath` (JS / Native) と
`WasmRepositoryPath` (Wasm) が実ファイルを参照し、`.git` ディレクトリ・
`gitdir:` ファイル・bare リポジトリを共通ルールで解決する。JVM ホストは
従来どおり `JvmRepository` を使うため、既存の挙動とテストは変わらない。

各ホストは `CliHost` の共通境界を通じて `readHostFile`、`homeDirectory`、
`xdgConfigHome`、`systemConfigPath`、`isWindows` を提供し、
`attachHostConfiguration` がこれらを `Repository.externalFileReader` /
`homeDirectory` / `xdgConfigHome` / `isWindows` と `GitConfig.xdgConfigHome`
へ束ねる。JVM / JS / Native / Wasm のすべてで system / global config の
`include.path` / `includeIf` と絶対パスの `core.excludesFile` を解決する。

### パス共通化

`HostPath` は `commonMain` にあり、JS / Wasm / Native が同じ POSIX / Windows の
字句パス規則を使う。JVM は従来どおり `java.nio.file.Path` を使う。`HostPath` は
ファイルシステムに触れず、`.` / `..` / 重複 separator の正規化、親・ファイル名・
コンポーネント単位の prefix 判定・相対化だけを行う。

### Okio バックエンド (JS / Native)

`kgit-cli` は JVM 以外で次の層を使う。

- `commonMain`: `HostPath` と `CliHost` / `FileStore` 境界。プラットフォーム API は
  置かない。
- `okioMain`: `OkioFileStore`、`OkioRepositoryPath`。`jsMain` と `nativeMain` が
  共有する。`com.squareup.okio:okio` のみに依存する。
- `jsMain`: `okio-nodefilesystem` の `NodeJsFileSystem` と、`node:fs` /
  `node:process` の型付き外部宣言。
- `nativeMain`: `NativeCliHost`、リポジトリ探索、Okio の `FileSystem.SYSTEM`。
  `nativeMain` は共通化メタデータとしてもコンパイルされるため、`platform.posix` は
  ここに置かない。C 関数の actual は `src/posixNativeMain` にまとめ、macOS / Linux /
  MinGW の各 leaf ソースセットが個別にコンパイルする。

`OkioFileStore` は `FileStorePaths.normalize` を JVM 実装と共有し、絶対パス、
`..`、NUL を拒否する。書き込み時は既存の祖先を `canonicalize` してルート外へ
出る symlink を拒否する。Okio にパーミッション API がないため、実行ビットだけは
`expect fun platformIsExecutable` / `platformSetExecutable` として
JVM (`java.nio`)、JS (`fs.statSync` / `chmodSync`)、Wasm/Node (`fs.statSync` /
`chmodSync`)、Native (`stat` / `chmod`) が実装する。MinGW では両方とも
no-op / false である。

### Wasm/Node バックエンド

Okio は wasmJs の共通コアを公開するが、`okio-nodefilesystem` の wasmJs 版は提供して
いない。`wasmJsMain` は Okio を使わず、`process.getBuiltinModule('fs')` /
`('path')` / `('buffer')` を `@JsFun` で同期的に呼ぶ小さな interop を持つ。
`process.getBuiltinModule` は Node.js 24 以降にしかないため、Wasm 実行ファイルには
Node.js 24 以降が必須である。

- `NodeInterop`: `lstat` / `stat` / `readFile` / `readRange` / `writeFile`（temp +
  rename）/ `mkdir` / `readdir` / `rm` / `rename` / `readlink` / `symlink` /
  `chmod` / `realpath` / `mkdtemp` と、fd 0/1/2 の読み書き。Long を JS に直接渡さず、
  範囲読みの offset は文字列で受け渡す。
- `WasmNodeFileStore`: `FileStorePaths` で絶対パス・`..`・NUL を拒否し、`lstat` の
  mode から file / directory / symlink を判定する。書き込みは同一ディレクトリの
  temp file + `rename` で、`createNew` は `wx`、実行ビットは `chmod`、symlink は
  `symlink` / `readlink` を使う。読み書きの前後に `realpath` でルート外リンクを
  拒否する。欠損は `NoSuchFileException`、上限超過は `FileTooLargeException` に
  変換する。
- `WasmCliHost`: `process.cwd()` / `process.env` / `process.exit`、fd 経由の
  バイナリ安全な標準入出力、`Date` ベースの時刻を提供する。一時ディレクトリは
  `mkdtemp`（0700 固定）を使わず、`WasmCliHost.kt` の `nodeMkdirOnce`（`mkdirSync`）
  で親ディレクトリ配下にランダム名で作成し、umask を尊重する（衝突時は最大 1000 回
  再試行）。リポジトリ探索は `RepositoryLocator` と `WasmRepositoryPath` を使い、
  `Repository.open` / `Repository.init` には `WasmNodeFileStore` を渡す。
- バイナリデータは Kotlin/Wasm の `Base64` と Node `Buffer` の間で往復する。
  `process.stdout` は使わず `fs.writeSync(fd, Buffer)` で書き切るため、
  `process.exit()` 後も出力が欠けない。

stdout / stderr はバイナリ安全でなければならない。JVM は `OutputStream`、JS と
Wasm は同期 `fs.writeSync(fd, Buffer)`、Native は `fwrite` + `fflush` を使う。
Node の `process.stdout` は `process.exit()` 時に未 flush の出力を落とすことが
あるため使わない。

## パッケージ構成 (jGit との対応)

| kGit | jGit | 役割 |
| --- | --- | --- |
| `org.kgit.core.ObjectId` | `ObjectId` | SHA-1 オブジェクト ID |
| `org.kgit.core.objects.*` | `RevBlob`, `RevTree`, `RevCommit`, `RevTag` | オブジェクトのエンコード/デコード |
| `org.kgit.core.storage.ObjectDatabase` | `ObjectDatabase`, `FileObjectDatabase` | ルーズオブジェクトの書き込み、ルーズ / pack の読み込み |
| `org.kgit.core.repo.Repository` | `Repository` | リポジトリのエントリポイント |
| `org.kgit.core.repo.RefDatabase` | `RefDatabase` | refs の解決・更新 |
| `org.kgit.core.index.DirCache` | `DirCache` | index (dircache) v2 |
| `org.kgit.core.revwalk.RevWalk` | `RevWalk` | リビジョン履歴の走査 |
| `org.kgit.core.diff.DiffAlgorithm` | `DiffAlgorithm` | Myers diff |
| `org.kgit.core.pack.*` | `PackFile`, `PackIndex`, `PackWriter` | pack / idx 形式 |
| `org.kgit.core.worktree.WorkTree` | `FileTreeIterator`, `WorkingTreeIterator` | 作業ツリー操作 |

## データ形式

- オブジェクト: `<type> <size>\0<payload>` を SHA-1 でアドレスし、zlib で圧縮して
  `.git/objects/ab/cdef...` に格納する。zlib 実装は commonMain の Pure Kotlin。
- refs: loose ref (`refs/heads/main` 等) と `packed-refs` を読み、更新は loose ref に書く。
  `HEAD` は `ref: refs/heads/main` のシンボリック ref をサポートする。
- linked worktree: `.git` ファイルの `gitdir:` が指す per-worktree Git directory と
  `commondir` を読み、objects / refs / common config を common directory から解決する。
  HEAD / index / logs / ORIG_HEAD / COMMIT_EDITMSG は per-worktree、`extensions.worktreeConfig`
  有効時の `config.worktree` も per-worktree に置く。`worktree add/list/remove/move/repair/
  prune/lock/unlock`、同一 branch の複数 worktree での checkout 防止、per-worktree の
  `.lock` ルーティング、`rev-parse --git-common-dir` に対応する。
- index: dircache v2/v3/v4。エントリは path 昇順、stat 情報、stage、mode、blob ID を持ち、
  末尾に SHA-1 チェックサムを付ける。v3 の extended flags (skip-worktree /
  intent-to-add) を読み書きする。拡張の分類は Git の規約に従い、upper-case
  (A-Z) は optional として未知でもバイト列を保持し、lower-case (a-z) は
  mandatory として未知なら拒否する。TREE などの揮発性拡張は index 更新時に
  破棄する。v4 は直前のエントリからの共通 prefix を Git の varint で剥がし、
  残りの suffix を格納する形式で読み書きする（8-byte padding なし）。split index
  (`link`) と sparse index は未対応。読み込み時はエントリのシリアライズ順序と
  stage の整合性 (stage 0 と 1..3 の共存禁止) を検証し、壊れた index を黙って
  並べ替えない。
- pack: `PACK` v2/v3 の読み込み (ofs-delta / ref-delta 解決、CRC32・pack/idx チェックサム検証)、
  idx v1/v2 の読み込みを実装する。ルーズオブジェクトを優先し、`objects/pack` 以下の任意の
  `<basename>.idx` と同名の `.pack` を遅延検出して透過的に読む。pack ごとに開いて検証し、
  壊れた pack は診断情報として保持したまま、正常な pack と loose による読み書きを継続する。
  pack 間の ref-delta は 1 つの解決コンテキストを共有し、delta 深さ (既定 4095、git が生成し得る
  上限)、累積展開量 (既定 1 GiB)、循環を pack 境界を越えて検査する。
  非空 pack は最初の index offset が 12 であること、空 pack は header 12 byte + trailer 20 byte
  の 32 byte ちょうどであることを検証する。pack v2 の書き出し (非 delta) と idx v2 の
  書き出し、reachability に基づく `gc`、`count-objects`、`verify-pack`、ローカルパスからの
  `clone` も実装する。CRC32 は Pure Kotlin。pack ライタは delta を作らないため Git の
  aggressive pack より大きくなるが、形式としては完全に有効である。idx v2 は CRC32 と
  64-bit large-offset テーブルを書き、pack の全 entry と CRC の対応を書き込み前に検証する。
  pack の変更検出は `objects/pack` のファイル名・サイズ・mtime のスナップショットに基づき、
  registry の refresh はロックで直列化する。同じサイズと mtime のまま差し替えた pack は
  リポジトリを開き直すまで古い index / pack を使い続けることがある。
- alternates: `<gitDir>/objects/info/alternates` を再帰的に最大 5 段、ファイル 1 MiB まで
  読み（C-quoted パスを含む）、loose / pack / cross-pack delta を alternate object directory
  から解決する。`gc` は alternates 先を変更せず、alternates にしかない到達可能 object を
  primary repository の新しい pack にコピーする。
- 文字コード: path は UTF-8 バイト列として扱い、core.quotepath 相当の表示は CLI 層で行う。

## 整合性の原則

- Git が書いたものを kGit が読み、kGit が書いたものを Git が読めることをテストで確認する。
- ハッシュとチェックサムは必ず検証する。不正なオブジェクトは黙って受け入れない。
- オブジェクト ID はバイト列 (20 bytes) を正とし、16 進文字列は境界でのみ扱う。
- tree エントリの並びは Git のツリーソート規則 (ディレクトリ名は `/` 付きで比較) に従う。
- タイムゾーンは `+0900` 形式のオフセットとして保持し、エポック秒と分離する。
- `FileStore.readRange` は実装必須で、各実装は要求された範囲だけを読み出す。ファイル全体を
  読んで切り出す既定実装は持たない。

## 既知の制限

kGit の対応範囲、既知の差分、固定上限、破壊的操作の公開順序と crash window は
[COMPATIBILITY.md](COMPATIBILITY.md) に一本化して記載する。個別の制限をここに
重複して列挙しない。

## テスト方針

- 共通テスト: 既知の SHA-1 / zlib ベクタ、オブジェクトのラウンドトリップ、tree ソート、
  index バイナリのゴールデンデータ、diff、revwalk。
- JVM 相互運用テスト: 一時ディレクトリで git CLI を実行し、双方向の読み書きを確認する。
  git が無い環境ではスキップする。
- プラットフォーム検証: `jsTest`、`macosArm64Test`、`wasmJsTest` が実際の一時
  ディレクトリで `FileStore`、`RepositoryLocator`、init → add → commit → log →
  status → diff を実行する。Wasm テストは executable / symlink を含む
  `ls-files --stage` と、利用可能なら `git fsck --strict` も確認する。
  `compileKotlinJs`, `compileKotlinWasmJs`, `compileKotlinMacosArm64`,
  `compileKotlinLinuxX64`, `compileKotlinMingwX64` を CI / 開発機で確認する。
- テストは実装の内部構造ではなく、外部から観測できる振る舞いを検証する。
