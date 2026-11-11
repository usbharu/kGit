# kGit 互換性

最終更新: 2026-11-12  
検証環境: macOS (darwin), git 2.56.0, Gradle 9.7.1  
状態の意味: **対応** = 実装済みで git と比較済み、**部分対応** = 主要ケースのみ、または制限付き、
**未対応** = 実装していない

この文書は「どこまで git と互換か」を正直に示すためのものです。網羅的な仕様適合の
主張ではなく、実際にテストした範囲と既知の差分を記録します。

## CLI コマンド

| コマンド | 状態 | git 2.56.0 で検証 | 備考 |
| --- | --- | --- | --- |
| `init` | 対応 | はい | `git fsck --strict` が受理。`--bare` / `--initial-branch` 対応 |
| `hash-object` | 対応 | はい | `-t` / `-w` / `--stdin` / `--literally`。git と同じ ID |
| `cat-file` | 対応 | はい | `-t` / `-s` / `-p` / `-e`。tree の表示形式も比較 |
| `rev-parse` | 対応 | はい | `^` / `~n` / `^{}` / range など。index の `:path` 構文は未対応 |
| `update-ref` | 対応 | はい | expected-old 付き更新、`--no-deref`、削除 |
| `symbolic-ref` | 対応 | はい | 読み書き、`--short`、`-d` |
| `show-ref` | 対応 | はい | `--head` / `--heads` / `--tags` / `--verify` / `--hash` |
| `add` | 対応 | はい | 実行ビット、symlink、`.gitignore`、pathspec、`-A` / `-u` |
| `rm` | 対応 | はい | `--cached`、`-r`、`-f`、安全判定を git と比較 |
| `ls-files` | 対応 | はい | `--stage` / `-o` / `-d` / `-m` / `-z` / `--exclude-standard` |
| `write-tree` | 対応 | はい | tree ID が git と一致 |
| `commit-tree` | 対応 | はい | tree / parent / message から同一の commit ID |
| `commit` | 対応 | はい | `-a` / `--allow-empty` / `-m` / `-F` / `--author`。エディタは起動しない |
| `log` | 対応 | はい | 既定、`--oneline`、`-n`、`--first-parent`、`--format` のサブセット |
| `diff` | 対応 | はい | 代表ケースで unified diff が一致。`--cached` / `--stat` / `--name-only` |
| `show` | 対応 | はい | commit と差分。`--stat` / `--name-only` / `--format` |
| `status` | 対応 | はい | porcelain v1 / short / long。`-z`、`-b`、untracked mode |
| `checkout` | 対応 | はい | branch / commit / path / `--detach` / `-b` / `-B` |
| `switch` | 対応 | はい | `-c` / `-C` / `--detach` |
| `branch` | 対応 | はい | 一覧、作成、削除、`-d` / `-D`、`-a` / `-v` |
| `reset` | 対応 | はい | `--soft` / `--mixed` / `--hard` |
| `merge` | 部分対応 | はい (単一 merge base) | ff / 3-way / conflict / `--abort` / `--no-commit`。制限は後述 |
| `tag` | 対応 | はい | lightweight / annotated、一覧、削除、`-f` |
| `gc` | 部分対応 | はい | `git verify-pack` / `git fsck` が受理。非 delta、古い pack は削除しない |
| `count-objects` | 対応 | はい | `-v` / `-H`。loose `size` は割り当てブロックではなく論理サイズ |
| `verify-pack` | 部分対応 | はい | delta chain の depth / base は一致。`size` 列は delta entry で差分あり |
| `clone` | 部分対応 | はい (ローカル) | ローカルパスのみ。通常 / bare、ref 配置と worktree を git と比較 |
| `help` | 対応 | 対象外 | `-h` / `--help` / `help <command>`。git のコマンドではない |

## オブジェクト・refs・index・pack

| 機能 / 形式 | 状態 | git 2.56.0 で検証 | 備考 |
| --- | --- | --- | --- |
| loose object の読み書き | 対応 | はい | zlib / SHA-1 は Pure Kotlin。`git fsck --strict` が受理 |
| blob / tree / commit / tag の encode/decode | 対応 | はい | 不正なヘッダ・サイズ・型を拒否 |
| pack v2/v3 の読み込み | 対応 | はい | `git gc --aggressive` が作った pack を読む |
| ofs-delta / ref-delta の解決 | 対応 | はい | pack 間 delta、循環検出、深さ・累積展開量の上限 |
| idx v1 の読み込み | 対応 | いいえ (合成 fixture) | CRC32 がないため entry CRC 検証なし。git 生成の v1 は未検証 |
| idx v2 の読み込み | 対応 | はい | fanout / offset / large-offset / checksum を検証 |
| pack v2 / idx v2 の書き出し | 対応 | はい | 非 delta。`git verify-pack` / `git fsck` が受理 |
| 空 pack の書き出し | 対応 | はい | 32 byte の空 pack を git が受理 |
| SHA-256 リポジトリ | 未対応 | 対象外 | SHA-1 前提。objectFormat=sha256 は拒否 |
| loose ref / packed-refs | 対応 | はい | loose が packed より優先。ロック付き更新 |
| シンボリック `HEAD` | 対応 | はい | detached HEAD も含む |
| reflog の追記 | 部分対応 | はい | commit / branch / checkout / merge などが追記。gc は書き換えない |
| linked worktree (`commondir`) | 未対応 | 対象外 | `.git` ファイルの `gitdir:` は追うが per-worktree 管理は未対応 |
| index v2 / v3 の読み書き | 対応 | はい | エントリ順、stat、stage、checksum、拡張を検証 |
| index 拡張の保持 | 部分対応 | はい | 未知の optional 拡張は保持。TREE は更新時に破棄。v4 / split index は未対応 |
| skip-worktree | 対応 | はい | `git update-index --skip-worktree` と相互運用 |
| intent-to-add | 対応 | いいえ (単体テスト) | index flag、status、diff、tree からの除外を検証 |
| gitlink (submodule) エントリ | 部分対応 | いいえ (単体テスト) | index 上の読み書き・表示のみ。submodule の作業ツリー更新は未対応 |
| 非 UTF-8 パス | 部分対応 | 一部 | index / tree は raw bytes を保持。作業ツリー操作は UTF-8 往復を要求 |

## 作業ツリー・履歴・差分

| 機能 | 状態 | git 2.56.0 で検証 | 備考 |
| --- | --- | --- | --- |
| `status --porcelain` | 対応 | はい | add / commit / checkout / merge 後の clean 判定を比較 |
| `.gitignore` / `core.excludesFile` | 対応 | はい | 相対・絶対・`~/` を解決。`~user` は未対応 |
| 実行ビット / symlink | 対応 | はい (POSIX) | Windows の filemode 完全互換は未検証 |
| checkout / reset の作業ツリー更新 | 対応 | はい | 失敗時の rollback と衝突検査を含む |
| リビジョン構文 | 対応 | はい | `^`、`~n`、`^{}`、`^{commit}`、`^{tree}`、`A..B`、`A...B`、`^A` |
| index の `:path` 構文 | 未対応 | 対象外 | `commit:path` / `tree:path` は対応 |
| unified diff | 対応 | はい | 代表ケースで `git diff` と一致。`-U<n>`、`--no-color` |
| `diff --cached` / `--stat` / `--name-only` / `--name-status` | 対応 | はい | 主要ケースを比較 |
| unmerged path の combined diff | 部分対応 | はい (代表形) | content conflict と add/add の代表形のみ。それ以外は `Unmerged path:` |
| バイナリ diff | 部分対応 | はい | binary 判定とメッセージ。完全な git の binary patch は未対応 |

## ブランチ・マージ・保守・clone

| 機能 | 状態 | git 2.56.0 で検証 | 備考 |
| --- | --- | --- | --- |
| branch の作成・一覧・削除 | 対応 | はい | 現在ブランチ、未マージ削除の拒否、reflog |
| checkout / switch | 対応 | はい | branch / commit / path / detach / force |
| reset (soft / mixed / hard) | 対応 | はい | HEAD・index・作業ツリーの更新 |
| tag (lightweight / annotated) | 対応 | はい | 一覧、削除、force update、tagger |
| fast-forward merge | 対応 | はい | HEAD・worktree・reflog を比較 |
| 3-way merge | 対応 | はい (単一 base) | 非衝突 merge、同一ファイルの非重複変更 |
| conflict marker / index stage | 対応 | はい | content / add-add / modify-delete / binary の代表形 |
| `merge --abort` / `--no-commit` | 対応 | はい | merge state と作業ツリーの復元を比較 |
| recursive merge base (criss-cross) | 未対応 | 対象外 | 複数 base を検出したら変更前に明示拒否 |
| file/directory conflict | 未対応 | 対象外 | `p` と `p/...` が同時に現れるケースを拒否 |
| rename detection | 未対応 | 対象外 | rename を add/delete として扱う |
| gitattributes merge driver | 未対応 | 対象外 | `merge=...` / custom driver を無視 |
| octopus merge | 未対応 | 対象外 | 3 個以上の親を拒否 |
| `gc` | 部分対応 | はい | 到達可能 object を 1 pack に。非 delta、メモリ上、古い pack は残す |
| `count-objects` | 対応 | はい | `count` / `in-pack` / `packs` / `size-pack` などを比較 |
| `verify-pack` | 部分対応 | はい | pack / idx の検証。delta entry の `size` 列のみ git と異なる |
| ローカル clone | 対応 | はい | 通常 / bare、HEAD branch、remotes、tags、worktree |
| fetch / push / network transport | 未対応 | 対象外 | `clone` はローカルファイルシステムのパスのみ |

## 実行した相互運用テスト

git がある環境で実行され、git が無い環境ではスキップされます。

| テスト | 内容 |
| --- | --- |
| `kgit-core` `GitCliInteropTest` | kGit と git の双方向オブジェクト読み書き、`git fsck` |
| `kgit-core` `IndexInteropTest` | index v2/v3、checksum、stage、git との round-trip |
| `kgit-core` `TreeBuilderInteropTest` | tree ID と並び順を git と比較 |
| `kgit-core` `PackInteropTest` | `git gc --aggressive` の pack 読み込み、複数 pack、破損検出 |
| `kgit-core` `Stage4BPackInteropTest` | kGit pack を `git verify-pack` / `git fsck` が受理、count-objects |
| `kgit-core` `MergeBaseInteropTest` | merge-base を git と比較 |
| `kgit-cli` `CliStage2InteropTest` | add / rm / ls-files / status / index / pathspec / `.gitignore` |
| `kgit-cli` `CliStage3AInteropTest` | revision / range / log / diff / show |
| `kgit-cli` `CliStage3BInteropTest` | branch / checkout / switch / reset / tag |
| `kgit-cli` `CliStage3CInteropTest` | ff / 3-way / conflict / abort / merge commit / fsck |
| `kgit-cli` `CliStage4BInteropTest` | gc / count-objects / verify-pack / clone の ref 配置と worktree |
| `scripts/interop-smoke.sh` | init → add → commit → log → diff → gc → clone の一気通貫 |

`scripts/interop-smoke.sh` は次を確認します。

1. kGit の init / add / commit 後に `git fsck --strict` が成功する
2. `git status --porcelain` が空になる
3. `git log` が kGit の commit を表示し、`kgit log --oneline` と一致する
4. 作業ツリー変更後の `kgit diff` が `git diff` と一致する
5. kGit の `gc` が作った pack を `git verify-pack` と `git fsck --strict` が受理する
6. kGit の clone を `git fsck` / `git status` が受理し、HEAD と log が一致する

## 既知の差分・制限

- **ネットワーク**: fetch / push / network transport はありません。clone はローカル
  パスのみです。
- **SHA-256**: SHA-1 前提です。`extensions.objectFormat=sha256` は拒否します。
- **index**: v4 と split index (`link`) は未対応です。v2 / v3 のみ読み書きします。
- **pack の読み込み**: `multi-pack-index`、`objects/info/alternates`、`.rev`、
  `.bitmap`、`.keep`、cruft pack の `*.mtimes` は無視します。
- **pack の書き出し**: delta を作らず、pack 全体をメモリ上で組み立てます。単一 pack が
  `kgit.maxPackSizeBytes` (既定 1 GiB) を超える場合は自動分割せずエラーになります。
  古い pack は削除しないため、到達不能オブジェクトが残る場合があります。
- **マージ**: 単一 merge base のみ。criss-cross の recursive merge base、file/directory
  conflict、rename detection、gitattributes merge driver、octopus merge は未対応です。
- **パス**: 非 UTF-8 の作業ツリーパスは制限付きです。index / tree 内の raw bytes は
  保持しますが、checkout / reset / merge は UTF-8 往復できない名前を変更前に拒否します。
- **CLI**: コミットメッセージの対話的エディタは起動しません。`-m` / `-F` が必要です。
  `status` の pathspec、`commit` の pathspec は未対応です。
- **count-objects**: loose の `size` は論理ファイルサイズの合計で、git の割り当て
  ブロック数とは一致しないことがあります。
- **verify-pack**: delta entry の `size` 列は、git が delta データのサイズを出すのに対し、
  kGit は解決後のオブジェクトサイズを出します。
- **reflog**: 書き込みは行いますが、`gc` による reflog の書き換えや期限切れ処理は
  行いません。

## テスト数 (参考)

2026-11-12 の実行結果です。テスト追加により変わります。

| ターゲット | テスト数 |
| --- | ---: |
| core JVM | 633 |
| core JS | 555 |
| core WasmJs | 555 |
| core macOS Arm64 | 555 |
| CLI (JVM) | 141 |
