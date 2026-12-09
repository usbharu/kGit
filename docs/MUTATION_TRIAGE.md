# Mutation survivor triage

2026-12-09 時点の JVM ACCUMULATE 結果と survivor の初期分類です。
`maxMutationRuns` は core pure 50 / services 5 / CLI 5 で実行しています。
ここでの score は「実行した mutation のうち kill できた割合」であり、コード全体の
mutation score ではありません。

> 初版のパッケージ別スコアは、閾値スクリプトが `UNTESTED` の後にある `SURVIVED` を
> マージしないバグで過大でした。2026-12-09 に merge を
> `KILLED > TIMED_OUT > SURVIVED > UNTESTED` に修正し、下記の値へ再計算しています。

## ACCUMULATE スナップショット

| 対象 | mutations | tested | killed | survived | timed out | score |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| core pure (max 50) | 2,951 | 1,692 | 1,075 | 617 | 0 | 63.5% |
| core services (max 5) | 4,324 | 258 | 164 | 94 | 0 | 63.6% |
| CLI JVM (max 5) | 4,384 | 139 | 90 | 49 | 0 | 64.7% |

### パッケージ別スコア（閾値検証より）

| profile | package | score | threshold |
| --- | --- | ---: | ---: |
| pure | `org.kgit.core.util` | 70.6% | 65% |
| pure | `org.kgit.core.objects` | 73.2% | 70% |
| pure | `org.kgit.core.index` | 55.8% | 50% |
| pure | `org.kgit.core.diff` | 45.7% | 40% |
| pure | `org.kgit.core.revwalk` | 71.1% | 50% |
| services | `org.kgit.core.ObjectId` | 100.0% | 90% |
| services | `org.kgit.core.fs` | 62.7% | 55% |
| services | `org.kgit.core.pack` | 64.3% | 60% |
| services | `org.kgit.core.repo` | 62.9% | 55% |
| services | `org.kgit.core.storage` | 46.7% | 40% |
| services | `org.kgit.core.worktree` | 70.6% | 65% |
| cli | `org.kgit.cli` | 64.7% | 60% |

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
  -Pmutflow.verificationMode=ACCUMULATE -Pmutflow.maxMutationRuns=50
python3 scripts/mutation-thresholds.py --profile pure \
  --results kgit-core/build/mutflow/jvm/results
```

services / CLI も同様です。閾値は現在のベースラインを下回らないように設定して
おり、実装変更でスコアが下がった場合に週次CIで検出します。

## 上流ブロッカー

CLI Native は mutflow 1.9.0 の mutated native link が
`actual type is kotlin.Char, expected kotlin.Int` で失敗するため、配線していません。
core の util / objects / diff を Native 対象外にしているのと同じバックエンド制約です。
初回 GitHub Actions run (2026-12-09) では core services / CLI JVM / Linux x64 /
MinGW x64 が成功しました。core pure は max 50 で `Zlib.kt` と `WildMatch.kt` の
非停止変異が timeout したため、該当行を `// mutflow:ignore` で抑制しました。再実行
では core pure を含む全ジョブと閾値ゲートが成功しています。MinGW x64 は
`windows-latest` で 627 discovered / 5 tested / 2 killed / 3 survived / timeout 0
を確認しました。`continue-on-error` は再現性確認まで残します。

## 次のアクション

1. `diff` と `WildMatch` の survivor を追加テストで減らす
2. CLI の formatting survivor を分類し、必要なら `runKg` の setup を分離する
3. services の maxMutationRuns を 20 に上げた実行時間を測る
