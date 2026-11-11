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
