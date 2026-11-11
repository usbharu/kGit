# kGit

kGit は Pure Kotlin / Kotlin Multiplatform で書かれた Git 互換実装です。JVM / JS /
Wasm / Native で共通のコアを持ち、Git のオブジェクト・ref・index・pack 形式を
直接読み書きします。jGit と同じ層構造 (Repository / ObjectDatabase / RefDatabase /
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
  読み込み、pack / idx v2 の書き出し (非 delta)
- **refs**: loose ref、`packed-refs`、シンボリック `HEAD`、reflog の追記、
  ロックファイルによる更新
- **index**: dircache v2/v3 の読み書き、拡張の保持、stage エントリ、チェックサム検証
- **作業ツリー**: `status`、`add`、`rm`、`ls-files`、`.gitignore`、実行ビットと
  symlink の保持
- **コミット履歴**: `commit`、`commit-tree`、`log`、`rev-parse`、`^` / `~n` /
  `^{}` / `A..B` / `A...B` などのリビジョン構文、`diff` / `show`
- **ブランチ操作**: `branch`、`checkout`、`switch`、`reset`、`tag`
- **マージ**: fast-forward、3-way merge、conflict marker と index stage、
  `merge --abort`、`--no-commit`
- **保守**: `gc`、`count-objects`、`verify-pack`
- **clone**: ローカルファイルシステムのパスからの clone (通常 / bare)

## 破壊的操作の安全性

checkout / reset / merge は、HEAD または branch の ref ロックと reflog ロックを
作業ツリー更新より先に取得し、期待する旧値を検証します。ロック競合や並行変更は
index / 作業ツリーを変更する前に失敗します。ref の公開に失敗した場合は、操作前の
index ファイルを byte 単位で、作業ツリーを内容・symlink の target・実行ビット単位で
復元します。復元対象には、操作前の staged 変更、unstaged 変更、強制 checkout / hard
reset で上書き・削除されるファイルや untracked ファイルが含まれます。復元にも失敗した
場合は、元のエラーと復元エラーを合わせて報告し、成功を報告しません。
conflict / `--no-commit` merge は `ORIG_HEAD` などの merge state を conflict の
作業ツリー公開より先に確定します。

`gc` は到達可能なオブジェクトを pack し、pack 済みになった loose object だけを
削除します。到達不能な loose object は削除しません。`gc --prune=now` は安全な
並行 prune を保証できないため、リポジトリを変更せずに exit 128 で拒否します。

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
| `init` | 空のリポジトリを作成する |
| `hash-object` | オブジェクト ID を計算し、必要ならオブジェクトを保存する |
| `cat-file` | オブジェクトの型・サイズ・内容を表示する |
| `rev-parse` | リビジョンを解決し、リポジトリのパス情報を表示する |
| `update-ref` | ref を作成・更新・削除する |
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
| `help` | トップレベルまたはコマンドのヘルプを表示する |

## クイックスタート

```sh
./gradlew :kgit-cli:installDist
export PATH="$PWD/kgit-cli/build/install/kgit-cli/bin:$PATH"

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

`kgit-cli help <command>` は `<command> --help` と同じ内容を表示します。
`git` が使える環境では、kGit が作ったリポジトリをそのまま `git status` /
`git log` / `git fsck` で確認できます。

## ライブラリとして使う

コア API は `kgit-core` の commonMain にあり、JVM / JS / Wasm / Native で共通です。
JVM のファイルシステムを使う `JvmRepository` と CLI だけが JVM 固有です。テストや
他プラットフォームでは `MemoryFileStore` を `Repository` に渡せます。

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

    // DirCacheFile: index v2/v3 の読み書き。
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

| ターゲット | コア | CLI | 永続化 | テスト数 (2026-11-12 時点) |
| --- | --- | --- | --- | ---: |
| JVM | 対応 | 対応 | `NioFileStore` (`java.nio.file`) | core 633 + CLI 141 |
| JS (Node.js) | 対応 | なし | `MemoryFileStore` / アプリ側の `FileStore` | 555 |
| WasmJs (Node.js) | 対応 | なし | `MemoryFileStore` / アプリ側の `FileStore` | 555 |
| macOS Arm64 | 対応 | なし | `MemoryFileStore` / アプリ側の `FileStore` | 555 |
| Linux x64 | コンパイル対象 | なし | `MemoryFileStore` / アプリ側の `FileStore` | この環境では未実行 |
| MinGW x64 | コンパイル対象 | なし | `MemoryFileStore` / アプリ側の `FileStore` | この環境では未実行 |

テスト数は実行環境や追加テストで変わります。CLI は JVM 向けで、Gradle の
`installDist` が生成する起動スクリプトはホスト OS 用です。

## ビルドとテスト

```sh
# 全体ビルド
./gradlew build

# CLI の実行ファイルを生成
./gradlew :kgit-cli:installDist

# JVM のコアテストと CLI テスト
./gradlew :kgit-core:jvmTest :kgit-cli:test

# ホストで実行できる全ターゲット (JVM / JS / Wasm / macOS など)
./gradlew :kgit-core:allTests
```

## 相互運用の検証

git 2.56.0 を基準に、次のような検証を行っています。

- kGit が初期化・作成したリポジトリを `git fsck --strict` が受理する
- kGit が書いた pack を `git verify-pack` と `git fsck` が受理する
- `git status --porcelain` が空になる (add / commit / checkout / merge 後)
- `git log --oneline` と `kgit-cli log --oneline` が一致する
- `git diff` と `kgit-cli diff` が代表ケースで一致する
- `git write-tree` / `git commit-tree` と同一のオブジェクト ID になる
- kGit の clone 結果を git が壊れていないと判定し、ref と作業ツリーを比較する

`scripts/interop-smoke.sh` は、ビルド済み CLI と git を使って
init → add → commit → log → diff → gc → clone を一通り検証します。

```sh
./gradlew :kgit-cli:installDist
./scripts/interop-smoke.sh
# CLI の場所を変える場合
KGIT=/path/to/kgit-cli ./scripts/interop-smoke.sh
```

## 性能の目安

開発マシンでの概算です。保証値ではありません。

- 10,000 ファイルの `add`: 約 2.9 秒
- 10,000 ファイルの `status`: 約 0.5 秒

## 既知の制限

詳細と回避方法は [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) を参照してください。

- ネットワーク transport、`fetch`、`push` は未対応。`clone` はローカルパスのみ
- `gc --prune=now` は未対応。到達不能オブジェクトの削除は行わない
- `CloneService` の既定 (`ownsDestination = false`) は失敗時に宛先を削除しない。
  部分的な内容が残るため、呼び出し元が後始末する必要がある
- SHA-256 リポジトリは未対応 (SHA-1 前提)
- index v4、split index (`link` 拡張) は未対応
- `multi-pack-index`、`objects/info/alternates`、cruft pack は未対応
- criss-cross 履歴で merge base が複数ある場合は recursive merge base を作らず、
  明示的に拒否する
- file/directory conflict (`p` と `p/...`) は互換な index を構成できないため拒否する
- `gitattributes` の merge driver (`merge=...`) と rename detection は未対応
- 非 UTF-8 の作業ツリーパスは制限付き。index / tree 内の raw bytes は保持するが、
  作業ツリー操作では UTF-8 へ往復できない名前を拒否する
- pack ライタは delta を作らず、pack 全体をメモリ上で組み立てる。サイズ上限は
  `kgit.*` 設定または `RepositoryLimits` で変更できる
- コミットメッセージの対話的エディタは起動しない (`-m` / `-F` が必要)

## 実装とライセンス

kGit は Git のオブジェクト形式・ref 形式・index 形式・pack 形式と、git CLI の
観測可能な挙動をもとに書かれた独自実装です。jGit は層構造の参考にしているだけで、
ソースコードのコピーはありません。

本リポジトリには LICENSE ファイルがありません。ライセンスは未定 (TBD) であり、
第三者向けにリリースする前のリリース判断事項です。開発版 0.1.0 として公開しています。
バージョン文字列は Gradle の project version と `org.kgit.VERSION` で一致させています。

## ドキュメント

- [docs/ROADMAP.md](docs/ROADMAP.md): ステージごとの実装範囲と受け入れ条件
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): 設計、データ形式、既知の制限の詳細
- [docs/COMPATIBILITY.md](docs/COMPATIBILITY.md): git 2.56.0 との互換性と検証項目
