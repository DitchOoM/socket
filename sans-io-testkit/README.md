# sans-io-testkit

The executable spec of the sans-io contract (`ContractSuite`, `MachineHarness`, `VirtualClock`) and the conformance kit
(`com.ditchoom.sansio.testkit.conformance`): rows as data, run at every split, accounted for in a per-suite ledger.
`everyOrder` runs a small world of machines, app calls, faults and timers in every order that can matter, and prints the shortest order that
breaks a rule: see the guide [Testing a protocol in every order](../docs/docs/guides/every-order.md).
Common code, JVM, Android, JS, wasmJs and every Kotlin/Native target; no test framework is brought (JUnit 4, JUnit 5 and
kotlin-test annotations are all carried).

## The kit's types

| Type | What it is |
|---|---|
| `CaseId` | What a case stands for. `CaseId.External` (`Autobahn(section, sub, case)`, `H3Spec(description)`, `Interop(test, scenario)`) is an id an external tool reports; `CaseId.Rfc(rfc, section, rule)` is one of our own rows. `.source` prints the id as Kotlin. |
| `Script` / `Step` / `Split` | A case's inbound events: `peer(bytes)`, `advance(d)`, `peerFinishes()`, `linkLost()`. `Split` is `Whole`, `ByteByByte` or `At(offset)`; `script.splits()` is every split worth running, `script.played(split)` the steps cut as it says. |
| `Case<V>(id, script, verdict)` | One row; `V` is the protocol's own verdict family (sealed, value equality). |
| `ConformanceTable<V>(name)` | Abstract test class. Give `cases` and `observe(case, steps): V` (play the steps on a fresh machine, answer the typed verdict). It inherits one test that runs every row at every split, reports all failing rows at once, and fails over `budget`. `replay(id, split)` reruns exactly one row. |
| `Replay(id, split, seed, platform)` | The paste-ready line every failure prints. |
| `Ledger` / `ledger(suite, pinned) { ... }` / `LedgerSuite` | Per suite: every pinned external id has exactly one `Disposition` (`InProcess(table, row)`, `ExternalOnly(ExternalReason)`, `NotApplicable(NaReason)`). `LedgerSuite` is the test: a missing id, an extra id or an `InProcess` row that is no longer in its table fails the build. |
| `noteCase(id, seed)` (`:testkit`) | In a `recordedTest`/`recordedBlocking` body: the case id, seed and replay line go into the failed test's flight bundle (`<method>.state.txt`). |

## Writing a case

### L0: a byte-codec row (the H2 table is the template: `http2/.../ConformanceTest.kt`)

```kotlin skip="sketch of a protocol's own table: its machine, frames and verdicts are the reader's own"
internal class FrameCases : ConformanceTable<Outcome>("my-frames") {
    override val cases = listOf(
        Case(CaseId.Rfc(9113, "6.1", "DATA on stream 0"), script { peer(buffer(frame(DATA, 0, 0, ascii("x")))) },
            Connection(H2Code.ProtocolError, H2Violation.Frame.WrongStreamZero)),
    )

    override fun observe(case: Case<Outcome>, steps: List<Step>): Outcome {
        val rig = Rig()
        for (step in steps) if (step is Step.Peer) rig.h.feed(step.bytes)
        return rig.outcome()          // the typed verdict: what the machine did
    }
}
```

An external id the row stands for is the row's own id (`CaseId.Autobahn(6, 4, 3)`), so the ledger line is
`inProcess("my-frames", CaseId.Autobahn(6, 4, 3))`.

### The ledger

```kotlin skip="sketch of a protocol's own ledger: its tables and pinned ids are the reader's own"
internal class AutobahnLedgerTest : LedgerSuite() {
    override val tables = listOf(Utf8Cases(), CloseCases())
    override val ledger = ledger("autobahn", pinned = pinnedAutobahnIds /* the tool's own committed list */) {
        inProcess("utf8", CaseId.Autobahn(6, 4, 1))
        externalOnly(CaseId.Autobahn(9, 1, 1), ExternalReason.Performance)
        notApplicable(CaseId.Autobahn(12, 1, 1), NaReason.FeatureNotOffered)
    }
}
```

### L1: a machine over a virtual clock

Same table; `observe` builds the machine with `MachineHarness(machine)` and plays `Step.Advance` with `h.advance(nanos)`.

### L2: transport over the sim fabric (`:quic-quiche-testfixture`)

```kotlin skip="uses :quic-quiche-testfixture, which is never published"
@Test fun transferSurvivesCorruption() = VirtualPair.with(
    options, oneWay = 20.milliseconds, linkSeed = 0x52,
    network = { both { dropBurst(0.03, 2); corruptEvery(n = 7, offset = 26, flipMask = 0x01, from = 10) } },
) { pair ->
    noteCase(CaseId.Interop("transfercorruption", 1), seed = 0x52)     // id + seed in the flight bundle
    ...
}
```

The link's one fault vocabulary is `testkit/.../fault/FaultSchedule` (`drop`, `dropBurst`, `delay`, `duplicate`,
`corrupt`, `reorder`, `blackholeFrom`); MTU, `rebind` and `hold` are operations on the link, not faults.

From another module's JVM tests (HTTP/3, WebTransport): depend on `:quic-quiche-testfixture` and add its `friendClasses`
as friend paths (`http3/build.gradle.kts` shows the four lines); see `Http3OverVirtualPairTest`.

## Budgets

L0 tables: 2 s on the JVM, scaled per target (Android x3, native x3, JS and wasmJs x5), enforced by the inherited test.
Each run prints `conformance <table> on <platform>: N cases, M runs, <time>`.
