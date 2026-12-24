# Which clock does my test use?

A test runs on virtual time unless it is a real integration test. Waiting is only half of it: a test that never waits still depends on
the machine's speed when the library under it reads the system's clock and takes another way on a slow host. So a rig has no default
clock. You name one, or the test does not compile.

| My test | Its clock |
|---|---|
| A client and a server of ours, no socket needed | `VirtualPair.with(options) { pair -> ... }`; time moves by `pair.runFor` and `pair.runUntil` |
| One connection over a scripted quiche | `ConnRig()`, moved by `rig.pass(at)` |
| Suspending code that waits on a `Clock` or `Clocks` | `HandClock()`, moved by `advance`; `awaitSleeping(n)` tells when the wait is in place |
| A handler pool, a gate or a queue whose subject is not time | `StillClock` for a loop's clock, `HandClock().clocks()` for `Clocks` |
| Real sockets, and the order of two threads is forced (a held caller, a latch) | `HeldClock()`: `hold()` before, `moveOn(nanos)` for the time you mean to pass, `letGo()` after |
| Real sockets, a foreign peer, the operating system, a cost or a measurement | `RealClock(RealTime.<why>)` |
| `kotlinx.coroutines.test` | `testScheduler.virtualClocks()` (`:testkit`), as `FakeNetwork` does |

A real socket alone is not enough for `RealClock`. If you hold a thread inside a connection, the loop's clock runs on meanwhile and
the library may leave it: use `HeldClock`.

## Before and after

Before, the caller held inside the connection left it after 2 ms of the system's clock. On a slow host the loop did the work and the test was red:

```kotlin
private val loops = LoopSet(1, sends = SendRule.InPlace, stack = testNetStack)

val held = holdAsCaller(client.conn, holder)
```

After, its stay takes the time the test says, and the other way has a test of its own (`moveOn(StreamSteer.LONG_STEP_NANOS)`):

```kotlin
private val clock = HeldClock()
private val loops = LoopSet(1, clock = clock, sends = SendRule.InPlace, stack = testNetStack)

clock.hold()
val held = holdAsCaller(client.conn, holder)
```

A rig without a socket needs no real clock at all:

```kotlin
val gate = SenderGate(realClock.clocks)      // before: its bound runs out on the machine's time
val gate = SenderGate(HandClock().clocks())  // after: it runs out when the test says so
```

## A rig I write

Take the clock as a parameter without a default, and pass it to everything the rig builds: `clock: RigClock` in `:quic-quiche`
(`connectCore`, `withCoreServer`, `withCoreEchoServer`), a `Clock` or `Clocks` elsewhere. Do not write `clock: Clock = MonotonicClock`.

## What the build checks

- **The compiler:** `LoopSet`, `HandlerPool`, `coreServe`, `ServerConfig` and the rigs over them have no default clock.
- **Rule TC** (`scripts/CoreDefaultsCheck.java`): test sources that name the system's clock, `RealClock` included, are listed in
  `scripts/rule-allowlist.txt` with a reason. "burn-down: convert" is the work list. The list only shrinks.
- **Rule DC:** a production declaration that defaults to the system's clock is a finding.
- **Rule RT:** a wait on the real clock in a test.

They do not see a clock inside another value. `TransportConfig.Default` carries the system's clocks: a test on virtual time gives its
config clocks of its own.
