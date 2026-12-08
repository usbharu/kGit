# Mutation testing (mutflow)

kGit では [mutflow](https://github.com/anschnapp/mutflow) を opt-in で使います。
通常の `build` / `check` では mutflow を適用せず、mutation testing を実行するときだけ
`-Pmutflow.enabled=true` を指定します。

## 対応ターゲット

| ターゲット | mutation testing | 備考 |
| --- | --- | --- |
| JVM | 対応 | `mutflowJvmTest` |
| linuxX64 | 対応 | Linux CI で実行 |
| mingwX64 | 対応 | Windows CI で実行 |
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
./gradlew :kgit-core:mutflowLinuxX64Test -Pmutflow.enabled=true
./gradlew :kgit-core:mutflowMingwX64Test -Pmutflow.enabled=true
```

現在の `mutflow` 設定は `kgit-core/build.gradle.kts` にあります。

```kotlin
if (mutflowEnabled) {
    extensions.configure<MutflowExtension> {
        commonDependencies = false
        targets = listOf(
            "org.kgit.core.util.**",
            "org.kgit.core.objects.**",
        )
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
- fuzz テスト、並行性テスト、外部プロセス起動テストは mutation 対象外にします。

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

### プロパティ上書き

実行時間を調整するときは Gradle プロパティで上書きできます。

```sh
./gradlew :kgit-core:mutflowJvmTest -Pmutflow.enabled=true \
  -Pmutflow.maxMutationRuns=20
```

`mutflow.verificationMode` の既定値は `LENIENT` です。survivor でビルドを失敗
させたいときだけ `-Pmutflow.verificationMode=STRICT` を指定します。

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
- `maxMutationRuns` は JVM ではテストクラスごと、Native ではターゲットごとの上限です。
  最初は小さく設定し、実行時間を測ってから増やします。
- `plugins { id(...) apply false }` のため、プロパティなしのビルドでも Gradle は
  mutflow プラグインを解決します。ただし compile/runtime classpath には mutflow の
  依存を追加しません。
