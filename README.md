# kGit

Pure Kotlin / Kotlin Multiplatform 製の Git 互換実装。jGit と同じ層構造を持ち、
Git のオブジェクト・ref・index・pack 形式を直接読み書きする。

> 開発中。ロードマップは [docs/ROADMAP.md](docs/ROADMAP.md)、設計は
> [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) を参照。

## ビルド

```sh
./gradlew build
./gradlew :kgit-cli:installDist
./kgit-cli/build/install/kgit-cli/bin/kgit-cli --help
```

## 使用例

```sh
kgit-cli init repo
cd repo
kgit-cli add .
kgit-cli commit -m "initial"
kgit-cli gc --aggressive
kgit-cli verify-pack -s .git/objects/pack/*.idx
```

## サイズ上限の設定

pack/loose オブジェクトの読み書き、pack の書き出しには上限がある。既定値は次の通り。

| 設定キー (`[kgit]`) | 既定値 | 内容 |
| --- | ---: | --- |
| `maxObjectSizeBytes` | 256 MiB | 読み書きする 1 オブジェクトの最大サイズ |
| `maxIndexSizeBytes` | 1 GiB | 読み込む `.idx` の最大サイズ |
| `maxDeltaDepth` | 50 | pack 間を含む delta chain の最大長 |
| `maxCumulativeDeltaBytes` | 1 GiB | 1 オブジェクト解決あたりの累積展開量 |
| `maxPackSizeBytes` | 1 GiB | `gc` が書き出す単一 pack の最大サイズ |
| `maxPackObjects` | 2^31-1 | 単一 pack に含める最大オブジェクト数 |

```sh
git config kgit.maxObjectSizeBytes 1073741824
git config kgit.maxPackSizeBytes 2147483648
```

同じ値は `RepositoryLimits` として `Repository` / `JvmRepository` の factory に渡すこともできる。
上限を超えた場合は無制限にメモリを確保せず、設定キーを含むエラーで停止する。

## 既知の制限

- pack ライタは pack 全体をメモリ上で組み立て、delta を作らない。`gc` は単一 pack が
  `maxPackSizeBytes` を超えると自動分割せず、明示的なエラーで停止する。巨大な
  リポジトリでは上限と JVM ヒープを引き上げるか、Git などで repack する必要がある。
- `gc --prune=now` は到達不能な loose object を削除する。古い pack は削除しないため、
  到達不能オブジェクトが古い pack に含まれる場合は残る。
- `clone` はローカルファイルシステムのパスのみを扱う。通常 clone は source `HEAD` の
  branch だけをローカル branch にし、全 head を `refs/remotes/origin/` に写す。source の
  `refs/remotes/` と custom ref はコピーしない。bare clone は head と tag のみをコピーする。
  ネットワーク transport、fetch、push は未対応である。
- `clone` の失敗時は destination を残さない (既存の空 directory は空のまま残す)。
- SHA-256 リポジトリ、`multi-pack-index`、alternates、split index、index v4 は未対応。
  詳細は [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) を参照。
