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
`('path')` / `('os')` を `@JsFun` で同期的に呼ぶ小さな interop を持つ。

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
  バイナリ安全な標準入出力、`os.tmpdir()` + `mkdtemp` の一時ディレクトリ、
  `Date` ベースの時刻を提供する。リポジトリ探索は `RepositoryLocator` と
  `WasmRepositoryPath` を使い、`Repository.open` / `Repository.init` には
  `WasmNodeFileStore` を渡す。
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
- index: dircache v2/v3。エントリは path 昇順、stat 情報、stage、mode、blob ID を持ち、
  末尾に SHA-1 チェックサムを付ける。v3 の extended flags (skip-worktree /
  intent-to-add) を読み書きする。拡張の分類は Git の規約に従い、upper-case
  (A-Z) は optional として未知でもバイト列を保持し、lower-case (a-z) は
  mandatory として未知なら拒否する。TREE などの揮発性拡張は index 更新時に
  破棄する。v4 と split index (`link`) は未対応。読み込み時はエントリの
  シリアライズ順序と stage の整合性 (stage 0 と 1..3 の共存禁止) を検証し、
  壊れた index を黙って並べ替えない。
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
- 文字コード: path は UTF-8 バイト列として扱い、core.quotepath 相当の表示は CLI 層で行う。

## 整合性の原則

- Git が書いたものを kGit が読み、kGit が書いたものを Git が読めることをテストで確認する。
- ハッシュとチェックサムは必ず検証する。不正なオブジェクトは黙って受け入れない。
- オブジェクト ID はバイト列 (20 bytes) を正とし、16 進文字列は境界でのみ扱う。
- tree エントリの並びは Git のツリーソート規則 (ディレクトリ名は `/` 付きで比較) に従う。
- タイムゾーンは `+0900` 形式のオフセットとして保持し、エポック秒と分離する。

## 既知の制限

- linked worktree (`git worktree add`) は未対応である。`.git` ファイルの
  `gitdir:` は追従するが、per-worktree の管理ディレクトリに置かれる `commondir` を読まず、
  `objects` と共通 refs を共通ディレクトリから解決しない。通常の linked worktree は
  `Repository.isGitDir` の検査で拒否される。
- `NioFileStore` のシンボリックリンク検査は「検査してから操作する」方式であり、
  検査と実際のファイル操作の間に親ディレクトリを外部への symlink に差し替えられると
  競合 (TOCTOU) が成立する。POSIX の `openat(2)` / `O_NOFOLLOW` 相当を共通 API に
  持ち込むまでの既知の制限とし、ストアルート外への書き込みは通常経路では拒否する。
- `OkioFileStore` は Okio の `FileMetadata` に存在しない値 (作成時刻など) を
  `0` として返す。`lastModifiedAtMillis` と `size` はバックエンドが返す場合だけ
  実値になる。Okio の `FileSystem` はパーミッションを公開しないため、実行ビットは
  プラットフォーム別ヘルパーで処理する。
- MinGW では POSIX 実行ビットが存在しないため `platformIsExecutable` は常に
  `false`、`platformSetExecutable` は no-op である。Git の index 上の mode は
  読み書きできるが、Windows のファイル属性には反映されない。symlink の作成も
  Windows の開発者モード / 管理者権限に依存する。
- `OkioFileStore` の symlink 検査も「検査してから操作する」方式であり、
  JVM の `NioFileStore` と同じ TOCTOU の窓が残る。Okio は `openat` /
  `O_NOFOLLOW` 相当を公開しない。
- Wasm/Node は Node.js 専用である。ブラウザにも WASI にも対応せず、Node の `fs` /
  `os` / `process` が存在しない環境では起動できない。絶対パスの `core.excludesFile`
  は読まず、`HOME` / `USERPROFILE` による `~` 展開だけを行う。
- `WasmNodeFileStore` の symlink 検査も「realpath で確認してから操作する」方式で
  あり、JVM / Okio と同じ TOCTOU の窓が残る。Windows では実行ビットが常に false、
  symlink 作成は Node の権限・設定に依存する。
- index v4 (path の prefix compression) と split index (`link` 拡張) は未対応。
  Git の既定 v2 と v3 のみ読み書きする。また `core.filemode=false` の環境では
  実行ビットを index の既存モードから保持するが、Windows での完全な filemode
  互換は未検証である。
- gitlink (submodule) エントリは index 上で読み書き・表示できるが、`add`/`rm` の
  作業ツリー操作は submodule の更新を解決しない。
- 非 UTF-8 の作業ツリーパスには既知の制限がある。index と tree 内の path は raw
  bytes のまま保持し、オブジェクトの読み書きでは失われない。`ls-files` は index
  エントリを raw bytes のまま出力し、`-z`・クォート表示・呼び出しディレクトリ
  からの相対化もバイト単位で行う。しかし作業ツリー操作は `FileStore` の String
  パスを経由するため、UTF-8 として同じ文字列にデコードされる異なるバイト列の
  ファイル名 (invalid UTF-8) を `status` や `status --porcelain -z`、untracked の
  `ls-files` で忠実に区別・再現できない。checkout/reset/merge は、作業ツリーを
  変更する前に全対象 path が UTF-8 へ往復変換できることと、デコード後の文字列が
  衝突しないことを検証し、満たさない場合は worktree/index/ref を変更せずに
  fatal error とする。バイト列単位の filesystem API を導入するまでは、そのような
  名前の完全なサポートは主張しない。
- criss-cross 履歴で best merge base が複数ある場合、recursive merge base の
  合成は未実装であり、worktree/index/ref/state を変更する前に
  `recursive merge bases are not supported` で明示的に拒否する。単一 base の
  three-way merge のみをサポートする。
- file/directory conflict (`p` と `p/...` が同時に結果に現れるケース) は互換な
  conflict index を構成できないため、worktree/index を変更する前に拒否する。
- 型が分岐した conflict (regular file / symlink / gitlink の組み合わせ) は ours を
  作業ツリーと index に残す。gitattributes による merge driver
  (`merge=...`, `driver`) と rename detection は未対応である。
- unmerged path の diff は、2 parent の combined diff のうち conflict marker を
  含む content conflict と add/add の代表形のみを Git 互換に出力する。それ以外
  (delete/modify、binary、marker を失った worktree など) は Git と同じ
  `Unmerged path: <path>` 行にフォールバックする。`diff --cached` は Git と同様に
  常に `Unmerged path:` を列挙する。
- checkout/reset/merge の worktree と index は、index.lock の取得、事前の blob
  読み込み・衝突検査、スナップショット、index の最後の publish により失敗時に
  ロールバックする。ref 公開に失敗した場合は、操作前の index ファイルを byte 単位で、
  作業ツリーを内容・symlink target・実行ビット単位で復元する。staged / unstaged の
  変更、強制 checkout / hard reset で上書き・削除される path、untracked file も
  スナップショットに含まれる。タイムスタンプ、所有者、実行ビット以外の permission
  は復元対象ではない。ref (HEAD/branch) の更新は worktree/index の publish 後に
  別のロックで行うため、その間の電源断に対する完全なトランザクションではない。
  HEAD の symbolic ref と object id は操作開始時にスナップショットし、作業ツリー変更
  直前と ref 更新直前 (expected-old 付き) に検証するが、検証と ref 更新の間には
  依然として TOCTOU の窓が残る。merge の `MERGE_HEAD`/`MERGE_MSG` も conflict index
  の publish 後に書くため、その間の失敗では conflict index だけが残る可能性がある
  (`MERGE_HEAD` が conflict index より先に存在することはない)。
- `merge --abort` は hard reset ではなく `reset --merge` 相当で、merge に関与した
  path のみ ORIG_HEAD から復元する。関与 path の作業ツリー編集は Git と同様に
  破棄し、非関与 path の unstaged 編集は保持する。関与 path が untracked file を
  含む directory に置き換えられている場合は、Git と同様に abort を拒否する。
- pack 読み込みは `objects/pack/pack-*.idx` と同名の `.pack` の組だけを対象とする。
  `multi-pack-index`、`.rev` (reverse index)、`.bitmap`、`.keep`、cruft pack の
  `*.mtimes` は無視する。複数 pack はそれぞれの idx をロードして横断解決するが、
  multi-pack-index による高速化や重複排除は行わない。`objects/info/alternates` も
  未対応であり、alternate object directory の pack / loose object は参照しない。
- idx は v2 に加えて v1 も読める。v1 には CRC32 がないため `crcAt` は 0 を返し、
  エントリ CRC 検証は行わない。v1 の 32-bit offset 制限もそのまま適用される。
  idx v2 の書き出しは CRC32 と large-offset テーブルに対応する。pack の読み込み時には
  pack 全体の SHA-1 を 64 KiB ずつ検証し、先頭 12 byte のヘッダ、idx の fanout /
  ソート順 / offset / large-offset 参照 / チェックサムを厳密に検査する。加えて非空 pack は
  最小 offset が 12、空 pack はファイルサイズが 32 byte であることを要求する。checksum が
  正しくても、先頭に未索引データがある pack や余分なデータを持つ空 pack は拒否する。
- pack ライタは非 delta のみを生成し、pack 全体をメモリ上に組み立てる。したがって
  `git gc --aggressive` が作る pack より大きくなり、`gc` を繰り返しても古い pack は削除しない
  (到達可能オブジェクトが複数の pack に重複して存在し得る)。これは到達不能オブジェクトを
  誤って削除しないための保守的な設計であり、`git fsck` / `git verify-pack` / その後の
  `git gc` はすべて受け入れる。単一 pack が `kgit.maxPackSizeBytes` (既定 1 GiB) を超える場合、
  `gc` は自動分割せず、上限値と設定キーを含む明示的なエラーで停止する。非常に大きな
  リポジトリでは上限とヒープを引き上げるか、外部ツールで repack する必要がある。
- `gc` は refs、`HEAD`、index、reflog の old/new 両方の id を到達可能性の根とする。gitlink
  (submodule) の commit はサブモジュール側のオブジェクトなので追跡しない。reflog は
  読み取り専用で、書き換えない。到達可能な loose object だけを、新しい pack の検証後に
  削除する。到達不能な loose object は削除せず、古い pack も削除しない。したがって
  到達不能オブジェクトが古い pack に含まれる場合も loose の場合も残る。`--prune=now`
  は、ref 作成と prune の削除を排他する共通ロックがなく、再検証後に作られた ref が
  削除対象の object を指し得るため、リポジトリを変更せず exit 128 で拒否する。
- `count-objects` の loose `size` は論理ファイルサイズの合計を KiB に切り捨てた値である。
  Git はファイルシステムの割り当てブロック (st_blocks) を数えるため、小さなファイルが多い
  リポジトリでは値が小さくなる。`count` / `in-pack` / `packs` / `size-pack` /
  `prune-packable` / `garbage` / `size-garbage` の判定は Git と同じ分類に従う。
- `verify-pack` の `size` 列は解決後のオブジェクトサイズを表示する。Git は delta entry の
  場合に delta データ自体のサイズを表示するため、この列だけは Git と一致しないことがある。
  `compressed-size` / `offset` / delta の `depth` と base id は pack の実データと一致する。
  CLI は複数の `.idx` 引数を受け付け、各 pack の出力を順に書き、1 つでも失敗すれば非ゼロを返す。
- `clone` はローカルファイルシステムのパスのみを扱い、ネットワーク transport、fetch、
  push は実装しない。通常 clone は source `HEAD` の branch だけをローカル branch にし、
  source の全 head を `refs/remotes/origin/` に写し、tag をコピーする。source の
  `refs/remotes/` やその他の custom ref はコピーしない。detached HEAD は同じ commit を指す
  branch のうち名前順で最初のものに接続し、該当 branch がなければ detached のままにする。
  bare clone は source head をローカル head、tag を tag としてコピーし、worktree、index、
  tracking ref、reflog を作らない。`remote.origin.url` は両方で設定する。
- clone は destination が空であることを要求する。コアの `CloneService` は
  `ownsDestination = false` が既定で、失敗時に destination を削除せず、部分的な内容を
  `CloneDestinationNotOwnedException` で報告する。`ownsDestination = true` は、
  呼び出し元が destination を排他的に所有している場合にだけ使用でき、失敗時は
  Git directory と working tree の下をすべて削除する。CLI は新規・既存の空
  destination のどちらも sibling の一時 directory に構築し、その一時 directory を
  排他的に所有して成功時に atomic rename で公開する。既存の空 directory は rename で
  置換され、チェック後に別プロセスがファイルを追加した場合は rename が失敗して
  そのファイルを残す。CLI の失敗時 cleanup は一時 directory だけを対象とする。
- pack の変更検出は `objects/pack` のファイル名・サイズ・mtime のスナップショットに
  基づく。同じサイズと mtime のまま pack を差し替えた場合は、リポジトリを開き直す
  まで古い index / pack を使い続ける可能性がある。registry の refresh はロックで直列化し、
  並行 refresh が古い snapshot を後から公開しないようにする。
- SHA-256 リポジトリ (`extensions.objectFormat = sha256`) は未対応である。オブジェクト
  ID、pack の trailer、idx の checksum はすべて SHA-1 を前提とする。SHA-256 の pack を
  読もうとした場合は object id 長やチェックサムの不一致として明示的に失敗する。
- 既定の上限は、オブジェクト 256 MiB (`kgit.maxObjectSizeBytes`)、idx 1 GiB
  (`kgit.maxIndexSizeBytes`)、delta 深さ 4095 (`kgit.maxDeltaDepth`)、1 オブジェクト解決あたりの
  累積展開量 1 GiB (`kgit.maxCumulativeDeltaBytes`)、書き出す単一 pack 1 GiB
  (`kgit.maxPackSizeBytes`)、1 pack のオブジェクト数 2^31-1 (`kgit.maxPackObjects`)。
  これらは repository config の `[kgit]` セクション、または `RepositoryLimits` を
  `Repository` / `JvmRepository` の factory に渡して変更できる。上限を超える entry は
  `CorruptPackException` などの明示的なエラーとして拒否し、無制限の allocation は行わない。
- `FileStore.readRange` は実装必須であり、各実装は要求された範囲だけを読み出す。
  ファイル全体を読んで切り出す既定実装は持たない。

- `core.excludesFile` はリポジトリ設定の値を読み、作業ツリーからの相対パス、
  絶対パス、`~/...` / `~` に対応する。ホームディレクトリは `Repository.homeDirectory`
  を境界としてプラットフォーム側 (JVM は `user.home`) が設定し、テストでは
  一時ディレクトリを注入できる。`~user` 形式はアカウントデータベースが必要なため
  未対応であり、その値は無視する。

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
