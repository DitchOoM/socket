# Ownership checks

A compiler plugin for our own builds. It reports places where a connection, a file, a buffer or a waiting caller can be left behind.
It changes no code, and nothing we publish contains it or depends on it. Without the switch below, a build does not know it exists.

## What it catches

| Report | The mistake | The usual repair |
|---|---|---|
| `LAUNCH_WITHOUT_END` | Work that owes something at its end (a `finally`, a `complete`, a `close`) is launched on a scope from outside. If that scope is over first, the work never starts and the end never comes. | `startOwed`, or a `coroutineScope` of the function |
| `LOST_ON_CANCEL` | `withContext`, `withTimeout` or `await` answers something that must be closed. A caller cancelled meanwhile gets its cancellation instead, and nobody has the value. | `heldUntilReturned` |
| `SHIELD_RAISES` | `withContext(dispatcher + NonCancellable)`. The block runs to its end, but the way back still raises the caller's cancellation, so the lines after it are skipped. | `withContext(NonCancellable) { withContext(dispatcher) { ... } }` |
| `ATOMIC_START` | `CoroutineStart.ATOMIC` written by hand. It begins on a scope that is over, but when the dispatcher refuses the work no end is said and the job stays for ever. | `startOwed` |
| `UNDELIVERED_ELEMENT` | A channel of things that must be closed does not say what becomes of one that no receiver got: it was cancelled with it inside, or its receiver was cancelled as it was handed over. | `onUndeliveredElement`, or an `Unclaimed` in place of the channel |
| `FLOW_OF_TAKEN` | A `flow { }` emits things that must be closed and that it took from a channel, itself or through a function of the same module that answers what it took. A collector cancelled meanwhile never sees one, and the channel has it no more. | A function that gives each one to a block; `receiveAsFlow` or `consumeAsFlow`, which emit without that gap |
| `UNDRAINED` | An `Unclaimed` of things that must be closed is made, and nothing in the class or function around it empties that one: a `poll` of it, a loop around its `next` that leaves when it is over, or a function of the same module that is given it and does so. What waits in it when the last taker is gone has no owner. | `close` it at the end, `poll` what is left and end each one |
| `TOLD_TOO_EARLY` | A waiter is let go (`complete`, `resume`), and an atomic or `@Volatile` property is written after that. On another thread the waiter runs in between and reads the state of before, or writes to it and is overwritten. | Write first, then tell |
| `NOT_GIVEN_BACK` | A function makes something that must be closed, and one of its ways out (a `return`, a `throw`, a cancelled suspension) neither closes it nor hands it on. | `heldUntilReturned`, `takeOnce`, a `finally` |

`ownership.txt` says what must be closed and by which functions. The checks know nothing else about our types: **a type that is not in
that file, and extends none that is, is not checked.** `Rules.kt` explains each kind of line. A name in the file that nothing declares any more would check nothing
and say nothing, so `java scripts/OwnershipNamesCheck.java .` fails on it, and `LibraryNamesTest` does the same for the names of
libraries.

## What it does not catch

**No report is no proof.** A review of the checks tried 149 ways to lose something: 70 are reported. These 79 are not:

| Not reported | Example | Shapes |
|---|---|---|
| A thing without a name of its own | `dial()`, `dial().send(x)`, `dial().number`, `dial().let { ... }` (`also`, `apply`, `with`), `dialOrNull()?.send(x)`, an `Outcome` nobody opens | 11 |
| A name that is not a plain `val x = call()` | `var`, a value set later, `?: return`, `if`, `when`, `try`, `as`, `run { }`, a nullable type, a default argument | 12 |
| Several at once, or one inside another value | `Pair(dial(), dial())`, `listOf(dial(), dial())`, `link to 1`, `Keeper(link)`, a loop over them, a class whose part it is | 7 |
| A maker that neither suspends nor stands in `ownership.txt` as `makes` | `val link = open()`, when the function never ends it itself | 2 |
| A thing that was lent, and never ended | `log(link)`, `link.sendAll()`, `val other = link`, a parameter nobody ends | 6 |
| A thing kept by something that never runs | a local function, an `object` | 2 |
| An `Outcome` or a `Result` kept in a `val` | `val out = tryDial()` and nothing more, `runCatching { dial() }.getOrNull()`, a `fold` on a name | 5 |
| Other ways between two coroutines | `withTimeout` in a shield, `awaitAll`, a `Deferred` nobody awaits, `suspendCancellableCoroutine`, `runInterruptible`, `Flow.first`, `select`, a wrapper of our own around `withContext` | 10 |
| What goes through a channel, but for its `onUndeliveredElement` | `send` or `trySend` that fails, `receive` whose answer is dropped, a loop over it, `tryReceive` | 6 |
| Work with an end, begun in another way | several statements of which one calls the function that owes the end, two functions deep, after a `delay`, in `apply` or `with`, `launchIn`, `produce`, `launch(block = ::f)`, a wrapper of our own, an end said by `resume`, `use`, `Channel.send` or `CompletableJob.complete` | 13 |
| A field | overwritten, set to null, a collection cleared | 5 |

Counted in our main sources (December 2026), what is reported covers what is frequent: a type behind a subclass or an override (over 100
places) and `error`, `require` and `check` as ways out (over 250). Of the names and the things without one each kind stands there up to 15
times; the ways to begin work were not counted.

Nor does it catch:

- a call that throws between making a thing and holding it, when the function has no `catch` or `finally` there: any call may throw, so a
  report for each would be noise;
- what happens only inside the block of an inline function that states no contract (`runCatching`), or of a loop, when the same block also
  ends it;
- a thing ended twice;
- other faults between threads. `TOLD_TOO_EARLY` does not look into the functions that are called after the waiter was told, nor at plain
  fields, nor behind a suspension, in a `catch` or outside the lambda that told. Five more kinds were tried over the JVM sources in
  December 2026 and left out, being right too seldom: an atomic loaded, decided on and stored (113 reports, 1 fault), looked at twice
  (50, 0), trusted over a suspension (14, 0), two atomics in one decision (41, 0), a `@Confined` class reached from elsewhere (539, none
  in the 60 read);
- test source sets, the benchmarks and the documentation's samples: they are not compiled with the checks.

## Run it

From the root of the repository:

```sh
scripts/ownership-checks.sh                             # every module, for each target this machine can compile; a report is an error
scripts/ownership-checks.sh :http:compileKotlinJvm      # only these compile tasks
scripts/ownership-checks.sh -Pownership=list compileKotlinJvm --continue    # all reports as warnings, none ends the run
```

The script builds and tests the checkers, keeps them in `~/.cache/ownership-checks` under a hash of their sources, and compiles with them.
Every compilation runs, nothing comes from a cache, and it fails when one ran without the checkers or none ran at all.

The local gates (`gate-snapshot.sh`, `alien-run.sh`, `prepush.sh`) compile with the checks already; `GATE_OWNERSHIP=off` leaves them out.
They may use the build cache: the checkers and `ownership.txt` are inputs of the compile tasks, so a cached result was made with the same rules.
In CI the job `ownership` compiles the Linux, JVM, Android and JS sources, and the macOS ABI job the Apple ones.

## A report

Read it as a question: who closes this when the caller goes away here? If somebody does, narrow the rule when the reason is a general
one (with a planted case in `src/test`), or write `@Suppress("NAME") // why` at the place. If nobody does, write a test that forces
that order, see it fail, and repair it.

## A new version of Kotlin

The plugin uses the compiler's own classes, which have no stable API. It is built with the Kotlin version of
`gradle/libs.versions.toml`, so an update can break it, and only it. In the pull request that updates Kotlin:

1. Run `./gradlew -p build-logic/ownership jar test`. To try a version before the update, add `-Pownership.kotlin=<version>`.
2. If it does not compile, a name in the compiler has moved: search the new compiler jar for the class and follow it. Tried so far:
   2.4.21, 2.5.0 and 2.5.20-Beta1 need no change, 2.4.0 needs one name changed and 2.3.0 two.
3. If the tests pass, the checks are right again: each rule has cases that must be reported and cases that must not.
4. If it takes longer than an hour, leave the checks out of that update and repair them after it. No build needs them.
