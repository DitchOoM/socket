# Footprint before the reorg: alpha05 (c1ac56829, `com.ditchoom:*:5.0.0-alpha05` from Maven Central)

What a minimal consumer of each published stack costs once shrunk. Plan §4.3 only had alpha02 numbers and no HTTP row; this is
the baseline the reorg's footprint budget gate compares against (red above +2 %). One round: the numbers are deterministic.

Built 2026-12-07 on the Mac Studio: AGP 9.5.1 R8 + resource shrinking (`proguard-android-optimize`, arm64-v8a, minSdk 28), Kotlin
2.4.21, kotlinx-coroutines 1.11.0, JDK 21, Xcode (iosArm64 release framework), Kotlin/JS production bundle (Node, IR).

| Probe (source in `scripts/footprint/{app,kmp}/src/<probe>`) | Android dex | classes | APK | Android .so | iOS framework (stripped) | iOS __TEXT | JS bundle | JS gzip -9 |
|---|---|---|---|---|---|---|---|---|
| `base` (empty app) | 1,424 | 1 | 20,570 | 0 | 575,616 (430,456) | 327,680 | 32,779 | 6,378 |
| `coro` (coroutines only) | 95,528 | 170 | 115,723 | 0 | 1,420,216 (1,023,440) | 786,432 | 314,270 | 51,801 |
| `tcp` (`socket`: ClientSocket connect, write, read) | 262,540 | 539 | 303,757 | 3,888 | 2,342,712 (1,669,056) | 1,277,952 | 765,056 | 121,065 |
| **`http`** (`http` + `socket`: HTTP/1.1 GET of `/`, text body) | **366,464** | 704 | 402,061 | 3,888 | **3,166,856 (2,260,280)** | 1,736,704 | **1,310,017** | 208,876 |
| `quic` (`socket-quic-default`: connect, open a stream) | 1,056,612 | 2,448 | 4,148,114 | 2,800,432 | 13,142,520 (9,968,832) | 7,602,176 | 787,792 | 122,221 |
| `h3` (`socket-http3`: one GET) | 1,267,304 | 2,840 | 4,361,106 | 2,800,432 | 13,962,976 (10,527,160) | 8,028,160 | 1,620,107 | 235,513 |

Over a coroutines app (`probe - coro`): tcp +167.0 KB dex / +0.86 MB stripped iOS / +451 KB JS; **http +271.0 KB dex / +1.24 MB
stripped iOS / +996 KB JS** (so the HTTP client costs +104 KB dex, +0.59 MB iOS, +545 KB JS over a bare TCP client); quic +961 KB
dex / +4.1 MB APK; h3 +1.17 MB dex. Alpha02's TCP row was +174.0 KB dex over coroutines: it has not grown. Units are bytes; "framework" is
the `Probe` binary, "stripped" is after `strip -x`.

Reading: the `quic` JS figure (788 KB) is smaller than `tcp` (765 KB) plus anything QUIC-specific because the JS probe's QUIC
path is dead-code-eliminated down to the unsupported stub; the `http` JS row is the largest per module and the one the split
(R8 dependency gate) is meant to move.

## Re-run

```sh
export JAVA_HOME=<JDK 21+> ANDROID_HOME=~/Library/Android/sdk       # ios needs macOS + Xcode
scripts/footprint/run.sh OUTDIR 5.0.0-alpha05                        # every probe and target, ~15 min cold
PROBES="http" TARGETS="android js" scripts/footprint/run.sh OUTDIR <version>
```

`OUTDIR/results.txt` has one `target|probe|k=v|...` line per measurement. The rig resolves the published artifacts of that version
from Central (`-PsockV`), so a step's tree must be published (or `publishToMavenLocal`, then add `mavenLocal()` to the two
`settings.gradle.kts`) before it can be measured. Gradle build outputs land in `scripts/footprint/{app,kmp}/build-<probe>` (ignored).
