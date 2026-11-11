Kotlin Multiplatformを使うこと。
gitとjGitとの互換性を常に保つこと。(ただし説明にgitではなくkGitを使うこと)
ライブラリを使う際はPure KotlinあるいはKotlin Multiplatformであること。
対応プラットフォームはKotlin/JVM、Kotlin/JS、Kotlin/Native(macOSArm64/mingw/linux)、Kotlin/WASMであり、プラットフォームごとの互換性を常に意識すること。
作業の各段階でコミットすること。
意味のないテストに注意し、常にt_wadaに怒られないテストを書くこと。

## 開発プロセス

- オーケストレーター(メインエージェント)が設計・工程管理・統合・検証を行う。
- 実装・テスト作成はOpenCodeのサブエージェントに委託する。
- 各ステージの完了時にCodex CLI (`codex exec`) でレビューし、妥当な指摘はサブエージェントが修正する。
- 各ステージは `docs/ROADMAP.md` の受け入れ条件を満たしてからコミットする。
- テストは振る舞いを検証するものにする。実装の写経や、常に真になるアサーションは書かない。
- git CLIとの相互運用テストを必ず含める(可能な環境では)。
