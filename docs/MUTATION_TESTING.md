# Mutation testing (mutflow)

kGit では [mutflow](https://github.com/anschnapp/mutflow) を opt-in で使います。
通常の `build` / `check` では mutflow を適用せず、mutation testing を実行するときだけ
`-Pmutflow.enabled=true` を指定します。

## 対応ターゲット

| ターゲット | mutation testing | 備考 |
| --- | --- | --- |
| JVM | 対応 | `mutflowJvmTest` |
| linuxX64 | 対応 | Linux CI で実行 (`profile=native`) |
| mingwX64 | 実験的 | Windows ホスト未検証。CI は `continue-on-error` |
| macOS Arm64 | 対象外 | mutflow が macOS 用 artifact を公開していない |
| JS / WasmJs | 対象外 | 通常テストのみ |

## 実行

JVM:

```sh
./gradlew :kgit-core:mutflowJvmTest -Pmutflow.enabled=true
```

テストクラスを絞る場合:

```sh
./gradlew :kgit-core:mutflowJvmTest -Pmutflow.enabled=true \
  --tests 'org.kgit.core.util.Crc32Test' \
  --tests 'org.kgit.core.util.Sha1Test'
```

Linux / Windows の Native:

```sh
./gradlew :kgit-core:mutflowLinuxX64Test -Pmutflow.enabled=true \
  -Pmutflow.profile=native
./gradlew :kgit-core:mutflowMingwX64Test -Pmutflow.enabled=true \
  -Pmutflow.profile=native
```

現在の `mutflow` 設定は `kgit-core/build.gradle.kts` にあります。

```kotlin
if (mutflowEnabled) {
    extensions.configure<MutflowExtension> {
        commonDependencies = false
        targets = when (mutflowProfile.get()) {
            // native: mutflow 1.9.0 の Kotlin/Native バックエンド制約により
            // index / revwalk のみ
            "native" -> listOf(
                "org.kgit.core.index.**",
                "org.kgit.core.revwalk.**",
            )
            // pure: 高速な純粋ロジック
            "pure" -> listOf(
                "org.kgit.core.util.**",
                "org.kgit.core.objects.**",
                "org.kgit.core.index.**",
                "org.kgit.core.diff.**",
                "org.kgit.core.revwalk.**",
            )
            // services: I/O・リポジトリサービス
            "services" -> listOf(
                "org.kgit.core.ObjectId",
                "org.kgit.core.fs.**",
                "org.kgit.core.storage.**",
                "org.kgit.core.pack.**",
                "org.kgit.core.worktree.**",
                "org.kgit.core.repo.**",
            )
            // full: JVM の全対象
            "full" -> listOf(
                "org.kgit.core.util.**",
                "org.kgit.core.objects.**",
                "org.kgit.core.index.**",
                "org.kgit.core.diff.**",
                "org.kgit.core.revwalk.**",
                "org.kgit.core.ObjectId",
                "org.kgit.core.fs.**",
                "org.kgit.core.storage.**",
                "org.kgit.core.pack.**",
                "org.kgit.core.worktree.**",
                "org.kgit.core.repo.**",
            )
            else -> error("unknown mutflow.profile: ${mutflowProfile.get()}")
        }
        verificationMode = mutflowVerificationMode.get() // default: LENIENT
        maxMutationRuns = mutflowMaxRuns.get()           // default: 50
    }
}
```

`LENIENT` の間は survivor があってもビルドは失敗しません。ベースラインが安定したら
`ACCUMULATE` / `STRICT` への移行を検討します。

## テストの書き方

mutation の対象になる操作だけを `runUnderTest { }` で包みます。setup と assertion は
外に置きます。

```kotlin
@MutationTest
class Crc32Test {
    @Test
    fun knownVector() {
        val actual = runUnderTest { Crc32.crc32("123456789".encodeToByteArray()) }
        assertEquals(0xCBF43926.toInt(), actual)
    }
}
```

- `runUnderTest` は `commonTest` の expect 関数です。`-Pmutflow.enabled=true` の
  JVM / Linux / MinGW では mutflow の `underTest`、macOS / JS / Wasm と
  プロパティなしのビルドでは no-op に解決されます。
- `@MutationTest` は mutflow 有効時の JVM テストでは `@MutFlowTest` に typealias
  されます。通常の `jvmTest` もこの annotation を持ちますが、mutflow プラグインが
  `MUTFLOW_INACTIVE=true` を設定するため mutation session は開始しません。
  Linux / MinGW の annotation は no-op で、`runUnderTest` の actual だけが
  mutation を有効にします。macOS / JS / Wasm はどちらも no-op です。
- `kgit-core` では mutflow プラグインを `kotlin { }` の評価後に適用し、
  その前に `applyDefaultHierarchyTemplate()` を明示的に呼んでいます。これは
  mutflow の mutated source set が追加する `dependsOn` によってデフォルト階層が
  抑制され、`nativeMain` の actual が見えなくなるのを防ぐためです。
- setup で production code を呼ぶ場合は、その呼び出しを `runUnderTest` の外に
  出してください。setup の mutation は survivor の原因を曖昧にします。
- 並行性テストと非決定的な fuzz は mutation 対象外にします。シード固定の差分 fuzz は
  決定的なので含めています。
- 外部プロセス（git CLI）の起動は `runUnderTest` の外に置きます。kGit の操作だけを
  包めば、相互運用テストも mutation 対象にできます。

## パイロット結果 (2026-12-08)

`--tests Crc32Test --tests Sha1Test` での結果です。`maxMutationRuns = 50` のため、
Sha1 は 88 個中 50 個だけ実行されています。

| テストクラス | discovered | tested | killed | survived | timed out | remaining |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Crc32Test | 19 | 19 | 19 | 0 | 0 | 0 |
| Sha1Test | 88 | 50 | 42 | 8 | 0 | 38 |

Crc32Test は初回の survivor のうち range validation を検証する
`rejectsInvalidRanges` を追加し、19/19 killed になりました。これは
「survivor → 振る舞いテスト追加 → mutation 再実行」のフィードバックループの
確認です。

既知の抑制:

| 箇所 | 分類 | 理由 |
| --- | --- | --- |
| `Crc32.kt:13` / `Crc32.kt:14` | 抑制済み | `Crc32.TABLE` の初期化は mutation session 開始前に走るため観測不能。`// mutflow:falsePositive` で抑制 |
| `Sha1.kt:32` / `41` / `43` / `79` / `87` | triage 中 | 等価変異かテストギャップかを確認中 |

survivor は次の 3 種類に分類して扱います。

- 実際のテストギャップ: 振る舞いを検証するテストを追加する
- 等価変異: `// mutflow:falsePositive` と理由を書く
- 対象外: テスト対象から外す理由を記録する

### util 全体 (Stage 9a)

`--tests 'org.kgit.core.util.*'` の結果です。`maxMutationRuns = 50` は JVM では
テストクラスごとの上限なので、discovered が多いクラスは未実行分が残ります。

| テストクラス | discovered | tested | killed | survived | remaining |
| --- | ---: | ---: | ---: | ---: | ---: |
| ByteArrayBuilderTest | 48 | 48 | 32 | 16 | 0 |
| Crc32Test | 19 | 19 | 19 | 0 | 0 |
| GitDateTest | 185 | 50 | 45 | 5 | 135 |
| GitPathQuoteTest | 59 | 50 | 29 | 21 | 9 |
| HexTest | 61 | 50 | 38 | 12 | 11 |
| Sha1Test | 88 | 50 | 42 | 8 | 38 |
| WildMatchTest | 241 | 50 | 41 | 9 | 191 |
| ZlibTest | 358 | 50 | 35 | 15 | 308 |

`GitPathQuoteTest` の survivor には `ByteArrayBuilder` の変異が含まれます。
`quote` が内部で builder を使うためで、テストクラス単位の verdict では別クラスの
テストが殺す変異も survivor として残ります。最終的なスコアは `ACCUMULATE` で
マージして評価します。

### objects 全体 (Stage 9b)

`--tests 'org.kgit.core.objects.*'` の結果です。

| テストクラス | discovered | tested | killed | survived | remaining |
| --- | ---: | ---: | ---: | ---: | ---: |
| CommitTest | 229 | 50 | 27 | 23 | 179 |
| FileModeTest | 18 | 18 | 18 | 0 | 0 |
| GitObjectCodecTest | 270 | 50 | 36 | 14 | 220 |
| PersonIdentTest | 80 | 50 | 43 | 7 | 30 |
| TagTest | 224 | 50 | 24 | 26 | 174 |
| TreeFlattenerTest | 75 | 50 | 36 | 14 | 25 |
| TreeTest | 208 | 50 | 26 | 24 | 158 |

FileModeTest は 18/18 killed です。他のクラスは `maxMutationRuns = 50` の上限と
テストクラス単位の verdict のため、未実行・他クラスで殺される変異を含みます。
survivor の triage と ACCUMULATE での再評価は次のステップです。
TreeFlattenerTest は FakeReader が flatten 中に `GitObjectCodec.decode` を呼ぶため、
Tree / FileMode の変異も含む統合的な測定になっています。

### index / diff / revwalk (Stage 9c)

`--tests 'org.kgit.core.index.*' --tests 'org.kgit.core.diff.*' --tests 'org.kgit.core.revwalk.*'`
の結果です。

| テストクラス | discovered | tested | killed | survived | remaining |
| --- | ---: | ---: | ---: | ---: | ---: |
| DiffServiceTest | 1158 | 50 | 14 | 36 | 1108 |
| SimilarityTest | 47 | 47 | 25 | 22 | 0 |
| MyersDiffTest | 343 | 50 | 27 | 23 | 293 |
| ThreeWayMergeTest | 371 | 50 | 26 | 24 | 321 |
| UnifiedDiffFormatterTest | 515 | 50 | 17 | 33 | 465 |
| DirCacheBuilderTest | 50 | 50 | 28 | 22 | 0 |
| DirCacheFileTest | 308 | 50 | 33 | 17 | 258 |
| DirCacheTest | 413 | 50 | 38 | 12 | 363 |
| MergeBaseTest | 405 | 50 | 35 | 15 | 355 |
| RevWalkTest | 472 | 50 | 21 | 29 | 422 |
| RevisionParserTest | 586 | 50 | 43 | 7 | 536 |

#### 非停止変異の抑制

次の変異は探索ループやインデックス計算を壊し、テストが終了しなくなります。
mutflow は timeout をビルド失敗として扱うため、`// mutflow:ignore` で抑制して
います。テストギャップではなく、非停止になる変異を除外するための措置です。

- `MyersDiff.kt:462`, `474`, `483`, `484`, `492`, `498`, `500`, `506`, `508`
- `DirCache.kt:180`, `585`
- `Zlib.kt:429`, `432`, `443`, `670`, `680` (max 50 実行で timeout を確認)
- `WildMatch.kt:306` (CI の max 50 実行で timeout を確認)

`// mutflow:ignore` は行単位で効くため、同じ行の有限な変異も一緒に抑制されます。
複数条件の行 (`MyersDiff.kt:471`, `477`) は条件を物理行に分割し、非停止になる
比較だけを抑制しました。単一条件のループ (`MyersDiff.kt:462`, `492`, `498`,
`506` と `DirCache.kt:180`) では、有限な境界変異も抑制対象に含まれます。
これは timeout をビルド失敗にしない mutflow の制約によるものです。

`DiffServiceTest` などの数字には、diff/index の内部で利用する `util` / `objects`
クラスの変異も含まれます。テストクラス単位の verdict である点に注意してください。

### プロパティ上書き

実行時間を調整するときは Gradle プロパティで上書きできます。

```sh
./gradlew :kgit-core:mutflowJvmTest -Pmutflow.enabled=true \
  -Pmutflow.maxMutationRuns=20
```

`mutflow.verificationMode` の既定値は `LENIENT` です。survivor でビルドを失敗
させたいときだけ `-Pmutflow.verificationMode=STRICT` を指定します。

### core services (Stage 9d)

`fs` / `storage` / `pack` / `worktree` / `repo` と root の ObjectId を追加しました。
`ObjectType` は enum で mutation point が 0 のため対象から外しています。重いテストが
多いため、`maxMutationRuns=5` でパッケージ単位に検証しています。

| 指標 | 値 |
| --- | ---: |
| discovered | 4,324 |
| tested | 258 |
| killed | 164 |
| survived | 94 |
| timed out | 0 |

`RefDatabaseConcurrencyTest` と `PackRegistryConcurrencyTest` は複数スレッドで
操作するため mutation 対象外です。`RefDatabaseConcurrencyTest` の単一スレッド
`deleteAll` テストは `RefDatabaseDeleteAllTest` に分離し、mutation 対象にしました
（110 discovered / 5 tested / 4 killed / 1 survived）。
`ObjectDatabase.kt:493` の展開上限チェックは、ガードを外す変異が inflate を
非現実的な時間にするため `// mutflow:ignore` で抑制しています。

### kgit-cli (JVM)

CLI は JVM の `jvmTest` だけを mutation 対象にしています。

```sh
./gradlew :kgit-cli:mutflowJvmTest -Pmutflow.enabled=true \
  -Pmutflow.maxMutationRuns=5
```

`CliTestSupport.runKg` が `Cli.execute` を `runUnderTest` で包むため、CLI の
インテグレーションテストでは各CLI実行が mutation active になります。セットアップの
CLI 呼び出しも同じヘルパーを使う場合があるため、JVM core の act-only ほど厳密では
ありません。テストギャップの判断は survivor の内容を確認して行います。

`CliNonRegularFileInteropTest` は `assertTimeoutPreemptively` で別スレッド実行する
ため、thread-local な mutflow session と互換がありません。通常の `jvmTest` には
残し、`mutflowJvmTest` からだけ除外しています。

全クラスを `maxMutationRuns=5` で実行した結果:

| 指標 | 値 |
| --- | ---: |
| mutation active なテストクラス | 40 |
| discovered | 4,384 |
| tested | 139 |
| killed | 90 |
| survived | 49 |
| timed out | 0 |

`CommonSourcePurityTest` は mutation 操作を持たないため baseline のみ、
`CliNonRegularFileInteropTest` はスレッド分離のため mutation 実行から除外しています。
`org.kgit.cli.fs.HostPath` など JVM の `Cli.execute` から到達しないコードは
mutation point として発見されません。JVM CLI のスコアは「CLI 実行から到達した
コード」のスコアです。49 survivor の triage は次のステップに残しています。

シード固定の差分 fuzz (`CliDifferentialFuzzInteropTest` / `CliFuzzRegressionInteropTest`)
は決定的なので mutation 対象に含めています。非決定的な fuzz は対象外です。

CLI の Native mutation は配線していません。mutflow 1.9.0 の mutated native
リンクを Docker Linux x64 で試すと、`actual type is kotlin.Char, expected
kotlin.Int` で失敗します（core の util/objects/diff と同じバックエンド制約）。
上流の修正待ちです。

## Native プロファイル

Native では `-Pmutflow.profile=native` を指定すると、`index` と `revwalk` だけを
mutation 対象にします。mutflow 1.9.0 の Kotlin/Native バックエンドは、`util` /
`objects` / `diff` の Char 演算や Long/Int 混在演算の変異で
`actual type is kotlin.Char, expected kotlin.Int` などの内部エラーを起こすためです。

Linux x86_64 (Docker, JDK 21 + toolchain 17) で以下を確認済みです。

```sh
./gradlew :kgit-core:mutflowLinuxX64Test -Pmutflow.enabled=true \
  -Pmutflow.profile=native -Pmutflow.maxMutationRuns=5
```

- 627 mutations discovered、5 tested、2 killed、3 survived、timeout 0
- baseline と mutation 実行、結果出力まで成功

MinGW x64 は GitHub Actions の `windows-latest` で同じ設定を実行し、627 discovered
/ 5 tested / 2 killed / 3 survived / timeout 0 で成功しました。再現性を確認するまで
`continue-on-error` の experimental ジョブとして残します。JVM では
`profile=full` が既定で、全対象パッケージを mutation します。

## CI

`.github/workflows/mutation.yml` が週次 (月曜 18:00 UTC) と手動実行で動きます。
PR 上で全ジョブを確認するときは `mutation-testing` ラベルを付けます
（`workflow_dispatch` は workflow がデフォルトブランチに無いと使えないため）。
ラベルが付いている間は、PR への push でも自動的に再実行されます。

- JVM core pure: `:kgit-core:mutflowJvmAccumulateReport` (`profile=pure`, default 50/class)
- JVM core services: `:kgit-core:mutflowJvmAccumulateReport` (`profile=services`, default 5/class)
- CLI JVM: `:kgit-cli:mutflowJvmAccumulateReport` (default 5/class、上限 20)
- Linux x64: `mutflowLinuxX64Test` (`profile=native`, default 5/target)
- MinGW x64: `mutflowMingwX64Test` (`profile=native`, experimental, default 5)
- JVM は ACCUMULATE の後、`scripts/mutation-thresholds.py` でパッケージ閾値を検証
- `scripts/test_mutation_thresholds.py` の回帰テストを独立ジョブで実行
- `max_runs` / `service_max_runs` / `native_max_runs` / `cli_max_runs` は手動実行時に上書き可能
- 2026-12-09 の GitHub Actions で core pure 50/class、core services 5/class、
  CLI 5/class、Linux / MinGW Native 5/target と閾値ゲートがすべて成功しています。
  それ以上の値は実行時間・timeout を未検証です
- テスト結果・ACCUMULATE レポート・Native の `build/mutflow` を artifact に保存

## ACCUMULATE とパッケージ閾値

JVM の package score は ACCUMULATE でマージした結果で検証します。

```sh
./gradlew :kgit-core:mutflowJvmAccumulateReport \
  -Pmutflow.enabled=true -Pmutflow.profile=pure \
  -Pmutflow.verificationMode=ACCUMULATE -Pmutflow.maxMutationRuns=50
python3 scripts/mutation-thresholds.py --profile pure \
  --results kgit-core/build/mutflow/jvm/results
```

- 閾値: [mutation-thresholds.json](../mutation-thresholds.json)
- 検証: [scripts/mutation-thresholds.py](../scripts/mutation-thresholds.py)
- 回帰テスト: [scripts/test_mutation_thresholds.py](../scripts/test_mutation_thresholds.py)
- merge は `KILLED > TIMED_OUT > SURVIVED > UNTESTED` の順で強い status を採用します。
  各テストクラスの結果ファイルは全 mutation point を含むため、単純な上書きでは
  survivor が untested に隠れます。
- 設定した package に tested mutation が 1 つも無い場合は失敗します（設定ミスや
  対象テストの消失を検出するため）。
- profile: `pure` (util/objects/index/diff/revwalk), `services` (ObjectId/fs/storage/pack/worktree/repo), `cli` (`org.kgit.cli` 全体)
- `maxMutationRuns` は JVMではテストクラスごとの上限です。ACCUMULATE の untested は
  スコアに含めません。閾値は CI と同じ実行予算（pure 50 / services 5 / cli 5）で
  較正しています。
- services / CLI の max 5 はパッケージごとのサンプルに対する回帰検出です。全 mutation
  のスコアを保証するものではないため、強化する場合は runs を増やして再較正します。

survivor の初期分類とバックログは [MUTATION_TRIAGE.md](MUTATION_TRIAGE.md) に
記録しています。

## 制限

- mutflow は macOS / JS / Wasm の artifact を公開していないため、これらは mutation
  対象外です。通常テストは引き続き実行します。`mutflowMacosArm64Test` は構成されても
  `onlyIf` でスキップされます。
- `mutflowLinuxX64Test` / `mutflowMingwX64Test` は、それぞれ Linux / Windows の
  ホストでだけ登録されます。macOS 上ではタスク自体が存在しません。
- `check` は mutation task を実行しません。mutation は必ず
  `mutflowJvmTest` / `mutflowLinuxX64Test` / `mutflowMingwX64Test` を直接実行します。
- `mutflowJvmTest` はモジュール内の全テストを baseline として実行します。対象を
  絞るときは `--tests` を使います。
- CLI の mutation は JVM のみです。CLI の Native テストバイナリは mutflow 1.9.0
  の Kotlin/Native バックエンドエラー（Char/Int）のため配線できません。
- MinGW x64 と初回 GitHub Actions weekly run は外部環境での確認待ちです。
- `maxMutationRuns` は JVM ではテストクラスごと、Native ではターゲットごとの上限です。
  最初は小さく設定し、実行時間を測ってから増やします。
- `plugins { id(...) apply false }` のため、プロパティなしのビルドでも Gradle は
  mutflow プラグインを解決します。ただし compile/runtime classpath には mutflow の
  依存を追加しません。
