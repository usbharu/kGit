# Mutation survivor triage

2026-12-09 時点の JVM ACCUMULATE 結果と survivor の初期分類です。
`maxMutationRuns` は core pure / services / CLI とも 5 で実行しているため、
discovered の大部分は untested です。ここでの score は「実行した mutation のうち
kill できた割合」であり、コード全体の mutation score ではありません。

## ACCUMULATE スナップショット

| 対象 | mutations | killed | survived | untested | score |
| --- | ---: | ---: | ---: | ---: | ---: |
| core pure | 2,951 | 157 | 112 | 2,682 | 58% |
| core services | 4,324 | 165 | 98 | 4,061 | 62% |
| CLI JVM | 4,384 | 90 | 49 | 4,245 | 64% |

### パッケージ別スコア（閾値検証より）

| profile | package | score | threshold |
| --- | --- | ---: | ---: |
| pure | `org.kgit.core.util` | 80.0% | 70% |
| pure | `org.kgit.core.objects` | 97.6% | 90% |
| pure | `org.kgit.core.index` | 93.9% | 80% |
| pure | `org.kgit.core.diff` | 65.4% | 40% |
| pure | `org.kgit.core.revwalk` | 75.0% | 50% |
| services | `org.kgit.core.fs` | 87.3% | 75% |
| services | `org.kgit.core.pack` | 93.1% | 75% |
| services | `org.kgit.core.repo` | 78.9% | 65% |
| services | `org.kgit.core.storage` | 100.0% | 60% |
| services | `org.kgit.core.worktree` | 85.7% | 75% |
| cli | `org.kgit.cli.Cli` | 81.1% | 70% |

## 分類

### 1. 等価・防御的変異

テストで観測するのが難しい、または挙動が変わらない変異です。代表例:

- `Crc32.kt` の range guard の境界変異の一部
- `Zlib.kt` のエラー型 swap、bit-count 境界
- `ObjectDatabase.kt` の展開上限チェック（ガードを外すと inflate が長時間化）
- `DirCacheEntry` のフラグ・境界チェック
- `PersonIdent` / `Tree` の防御的な上限チェック

`MyersDiff` / `Zlib` / `ObjectDatabase` / `DirCache` の非停止変異は
`// mutflow:ignore` で抑制し、理由を各所にコメントしています。

### 2. 既に対応したテストギャップ

- `Crc32Test`: invalid range の振る舞いテストを追加（19/19 killed）
- `ByteArrayBuilderTest`: invalid range / empty buffer / long ASCII を追加
- `SimilarityTest`: identical / rename / unrelated / size gap / binary を追加
- `FileModeTest`: 18/18 killed
- `RefDatabaseDeleteAllTest`: 単一スレッドの deleteAll を concurrency クラスから分離

### 3. 残っている triage バックログ

- `org.kgit.core.diff`: `MyersDiff` / `DiffService` / `ThreeWayMerge` の比較・
  境界変異。diff の入出力ケースを増やす余地が大きい
- `WildMatch`: pathname / character class / escape の survivor
- `GitDate`: timezone / date boundary の survivor
- `repo` / `storage`: エラー経路・破損データ経路の survivor
- `org.kgit.cli.Cli`: `startsWith` / `quoteHighBytes` / `line` などの formatting
  survivor。CLI は `runKg` が setup も包むため、kill の帰属に注意

## 閾値

`mutation-thresholds.json` に profile ごとの package 閾値を定義し、
`scripts/mutation-thresholds.py` で ACCUMULATE JSON を検証します。

```sh
./gradlew :kgit-core:mutflowJvmAccumulateReport \
  -Pmutflow.enabled=true -Pmutflow.profile=pure \
  -Pmutflow.verificationMode=ACCUMULATE -Pmutflow.maxMutationRuns=5
python3 scripts/mutation-thresholds.py --profile pure \
  --results kgit-core/build/mutflow/jvm/results
```

services / CLI も同様です。閾値は現在のベースラインを下回らないように設定して
おり、実装変更でスコアが下がった場合に週次CIで検出します。

## 上流ブロッカー

CLI Native は mutflow 1.9.0 の mutated native link が
`actual type is kotlin.Char, expected kotlin.Int` で失敗するため、配線していません。
core の util / objects / diff を Native 対象外にしているのと同じバックエンド制約です。
MinGW x64 の実行検証と初回 GitHub Actions weekly run は、それぞれ Windows ホストと
リモートCIが必要なため未実施です。

## 次のアクション

1. `diff` と `WildMatch` の survivor を追加テストで減らす
2. CLI の formatting survivor を分類し、必要なら `runKg` の setup を分離する
3. maxMutationRuns を pure 50 / services 20 に上げた実行時間を測る
4. 初回 GitHub Actions 実行を確認する
5. MinGW x64 の experimental job を実機確認する
