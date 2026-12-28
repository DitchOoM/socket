---
id: every-order
title: Testing a protocol in every order
sidebar_label: Every order of events
---

A protocol's code runs on one thread, so most of its bugs are not races between threads. They are orders of events that nobody tried: the
answer arrives just after the time limit, the peer closes while the next request is leaving, the app cancels as the last byte comes in.

`everyOrder` (in `com.ditchoom:sans-io-testkit`) tries them. You describe a small **world**: the machines, what the app may do, what the
network may do, and what must always hold. It runs that world in every order that can matter, on a clock that moves only when it is told to,
with no thread and no network. When an order breaks a rule you get the shortest one, in words, and as a test to paste.

It is experimental like the rest of the kit: opt in to `com.ditchoom.sansio.ExperimentalSansIoApi`.

```kotlin skip="Gradle build script"
// commonTest
dependencies {
    implementation("com.ditchoom:sans-io-testkit:<version>")
}
```

## A protocol of your own

The client sends `?` and the server answers `!`. The client waits one second at most. Both sides are a `Machine`: bytes in, bytes out, and the
time as a number.

```kotlin top
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.after
import kotlin.time.Duration

/** Asks one question, and tells the app its answer: what the server said, that it took too long, or how the connection ended. */
@OptIn(ExperimentalSansIoApi::class)
class Asking(private val within: Duration, private val tell: (String) -> Unit) : Machine {
    private enum class Stage { Quiet, Owed, Asked, Over }

    private var stage = Stage.Quiet
    private var limit = Nanos(0)

    /** The app asks, once. The link has to be flushed after it. */
    fun ask() {
        if (stage == Stage.Quiet) stage = Stage.Owed else tell("the connection ended")
    }

    override fun onFlush(out: Outlet, now: Nanos): Next {
        if (stage == Stage.Owed && out.buffer().remaining() > 0) {
            out.buffer().writeByte('?'.code.toByte())
            out.cut(Mark.EndOfMessage)
            limit = now.after(within)
            stage = Stage.Asked
        }
        if (stage != Stage.Asked) return Next.Idle
        if (now.raw < limit.raw) return Next.wakeAt(limit)
        answer("too late")
        return Next.Idle
    }

    override fun onBytes(input: Inlet, mark: Mark, now: Nanos): Want {
        while (input.bytes.remaining() > 0) {
            val byte = input.bytes.readByte()
            if (byte == '!'.code.toByte()) answer("yes")
        }
        return Want.More
    }

    override fun onEnd(end: Failure, now: Nanos) {
        if (stage == Stage.Owed || stage == Stage.Asked) answer("the connection ended")
        stage = Stage.Over
    }

    private fun answer(said: String) {
        stage = Stage.Over
        tell(said)
    }
}

/** Answers every question. */
@OptIn(ExperimentalSansIoApi::class)
class Answering : Machine {
    private var owed = 0

    override fun onFlush(out: Outlet, now: Nanos): Next {
        while (owed > 0 && out.buffer().remaining() > 0) {
            out.buffer().writeByte('!'.code.toByte())
            out.cut(Mark.EndOfMessage)
            owed--
        }
        return Next.Idle
    }

    override fun onBytes(input: Inlet, mark: Mark, now: Nanos): Want {
        while (input.bytes.remaining() > 0) if (input.bytes.readByte() == '?'.code.toByte()) owed++
        return Want.More
    }

    override fun onEnd(end: Failure, now: Nanos) = Unit
}
```

There is a bug in it. An example test for the answer passes, and so does one for the time limit.

## The world

```kotlin top
import com.ditchoom.sansio.testkit.orders.Awaited
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder

@OptIn(ExperimentalSansIoApi::class)
fun World.oneQuestion() {
    lateinit var wait: Awaited
    val asking = Asking(within = 1.seconds) { wait.answered(it) }
    val client = link("the client", asking)
    val server = link("the server", Answering())
    joined(client, server)

    var asked = false
    wait = awaits("the question", at = client) { asked }
    may("the app asks", client) {
        asked = true
        asking.ask()
        client.harness.flush()
    }
    may("the client's network goes away", client) { client.harness.lose() }
}

@OptIn(ExperimentalSansIoApi::class)
@Test
fun aQuestionIsAnsweredOnce() {
    everyOrder { oneQuestion() }.assertComplete()
}
```

- `link` puts a machine on a scripted link, and `joined` carries what one writes to the other. Each arrival is an event of its own.
- `may` is something that happens at any moment, once, or never. `comes` is something that happens in the end, at any moment.
- `awaits` is a wait of the app. It has to be answered exactly once in every order.
- A timer is an event too. It may go off before the bytes that are on their way, as it does on a slow network.

The test fails:

```text
"the question" was answered twice: too late, then yes
The shortest order that breaks it (no named event can be left out; found with 5 events):
 > 1. the app asks
 > 2. time passes to 1000 ms
 > 3. the client is woken as it asked for
       "the question" is answered: too late
   4. the server gets what the client wrote (1)
   5. the client gets what the server wrote (1)
As a test:
theOrder(
    "the app asks",
    "time passes to 1000 ms",
    "the client is woken as it asked for",
) {
    // the same world
}
```

The time limit passed, the app was told, and then the answer came and the app was told again. The cure is one line at the start of `answer`:
`if (stage == Stage.Over) return`. With it the test passes: 19 orders are every one that can matter.

The lines marked `>` are the events that have to be named. The others came by themselves.

## What is checked

Without being asked, in every order:

| Rule | A fault when |
|---|---|
| Every wait is answered once | a wait of `awaits` is never answered, or answered twice |
| No memory is kept | a buffer taken from `memory`, or a slice a machine kept, is still out in the end |
| No end names the wrong side | an answer says that the peer closed when only we did, or the other way round |
| The same order goes the same way | the same events in a new world lead somewhere else, so a recording could not be replayed |
| The rules of `MachineHarness` | a machine writes after its end, spins, reads what it was not lent, and so on |

Your own rules: `always("...") { }` is asked after every event, `inTheEnd("...") { }` when nothing is left to happen.

### One fact, several holders

Two parts of your code that each keep a copy of one fact can disagree for a moment, and the next bug lives in that moment. Name the fact and
who holds it, and the run lists each stale copy, with the order that made it, also when everything ends well:

```kotlin top
import com.ditchoom.sansio.testkit.orders.World
import com.ditchoom.sansio.testkit.orders.everyOrder

class Pool { var open = 1 }

@OptIn(ExperimentalSansIoApi::class)
fun World.connectionThatEnds(pool: Pool) {
    var ended = false
    comes("the peer closes") { ended = true }
    comes("the pool hears of it", whenever = { ended }) { pool.open = 0 }
    oneFact("the connection has ended") {
        holder("the connection") { ended }
        holder("the pool") { pool.open == 0 }
    }
}

@OptIn(ExperimentalSansIoApi::class)
@Test
fun nobodyHoldsAStaleCopy() {
    everyOrder { connectionThatEnds(Pool()) }.assertOneView()   // fails, and names the pool
}
```

News that is still travelling from outside your process is no fault: say so with `onItsWay`. The cure is seldom to send the news faster. Let
one part own the fact, and let the others ask it.

## Which orders are left out

Three events have six orders, ten have millions. Two events are **independent** when swapping them changes nothing, and then one of the two
orders is enough. Nobody has to guess that. Two events are taken as dependent when any of these holds:

- one party was reached by both: the parties you named (`may("...", client)`), and every link that was seen to take a turn;
- one of them makes the other possible or impossible;
- a rule looks at both, as `always` without a party does.

An event with no party named reaches everybody, so forgetting to name one costs time and hides nothing. The first time two events are taken
as independent, both orders are run and compared, and the test fails if they differ. Keep a world small: one or two connections, one or two
calls, one fault.

When there are still too many, nothing is cut in silence. `Effort` says how many orders to run, those in which the fewest events had to wait first, and how
many more to draw from a seed. The answer says what was not run, and `assertComplete()` fails if anything was left:

```kotlin top
import com.ditchoom.sansio.testkit.orders.Effort

@OptIn(ExperimentalSansIoApi::class)
@Test
fun withABudget() {
    // Prints for example: 200 orders run, NOT every one: 31 known ones are left, 50 more were drawn from seed 1
    println(everyOrder(Effort.Default.withRuns(200).withSamples(50)) { oneQuestion() })
}
```

## Running one order again

The failure ends in a call to paste. `theOrder` runs the events you name, in that order, and lets everything else happen by itself in between:

```kotlin top
import com.ditchoom.sansio.testkit.orders.theOrder

@OptIn(ExperimentalSansIoApi::class)
@Test
fun theAnswerComesAfterTheLimit() {
    theOrder("the app asks", "time passes to 1000 ms", "the client is woken as it asked for") { oneQuestion() }
}
```

## Coroutines

Code that suspends takes part too. `turns()` in `com.ditchoom:io-testkit` is a dispatcher whose every resumption is an event of the world, and
`calls` starts a suspending call that must be answered once and may be cancelled at any moment. What happens between two threads inside one
call is not an order of events and is not tried here: that is a job for a tool like Lincheck.
