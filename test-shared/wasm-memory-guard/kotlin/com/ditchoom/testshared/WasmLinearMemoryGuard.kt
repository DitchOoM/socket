@file:OptIn(ExperimentalWasmJsInterop::class, ExperimentalStdlibApi::class)

package com.ditchoom.testshared

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.LinearMemoryAllocator
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool

/**
 * Fails a wasmJs test class that leaves linear memory behind. wasm's linear memory is not garbage collected and never
 * shrinks, and every test of a module shares one pool: a fixture that does not give its buffers back is memory no later
 * test gets, until the pool's ceiling turns a green suite red somewhere else.
 *
 * The Node runner reports through TeamCity service messages on the console, one `testSuiteStarted` and one
 * `testSuiteFinished` around each class. This reads the allocator at both and, when the class kept more than its bound,
 * reports one more failed test inside that class, [GUARD_TEST], so the class is the thing that fails and the message
 * names the tests that kept the memory. kotlin.test has no class-level hook of its own, and the runner's adapter is
 * internal.
 *
 * Before it reads the allocator at either end it empties the idle runs of the shared pool, `BufferPool.io` ([settle]): that pool keeps
 * runs warm for the next taker on purpose, within a bound, so they are the library's and not a test's. `trim` returns only the
 * runs nothing holds, and a slab with a run still out cannot go back, so what is left after it is what a test took and did not
 * give back; a test never has to empty the pool itself. That also gives the pool's own count of runs out: after the trim every
 * slab with no run out is gone, so a run left idle ([idle]) belongs to a slab some run is still out of, and a class that ends with
 * more of them than it began with took a run and did not give it back, however few bytes that is.
 *
 * OPEN: three http-testkit classes (`AnswerEndsTests`, `AppReplayTests`, `ScrubTests`) end with `runsOut=1` and 1.3 to 1.6 MB kept. Read on
 * the JVM with the pool's own counters, the same scenario takes one run for the call and has none out after the client's `shutdown()` and
 * an idle scheduler, and the leak kit reports no LEAK or HELD for those classes: no test and no kit code keeps a run. Ending the canned
 * servers and the owners before the body ends changed no number, and pinning the first slab did not trip on a deliberate leak. Treat the
 * idle-run count after [settle] as this allocator's accounting until a per-allocation record on wasm says otherwise.
 *
 * What it counts, off [LinearMemoryAllocator]'s own counters:
 *  - kept: the bytes taken and not released (`totalAllocated - freeListBytes`) at the class's end less at its start;
 *  - grown: how far the pool had to grow, the high-water mark a class's peak need set. This one never comes back.
 */
internal object WasmLinearMemoryGuard {
    /**
     * What a class may keep once it is done: what the library keeps warm on purpose, never a fixture. Measured on the fixed tests,
     * the most a class keeps is 69 480 B (the scoped-read model's staging pool, filled with a few small buffers); the next is
     * 65 536 B (`ScratchChunks`' one 64 KiB chunk, kept for the next positioned read). 128 KiB leaves room for one of each and
     * for nothing a test took and forgot: the leaks this replaced were 1 KiB to 56 MiB a class.
     */
    const val MAX_KEPT_BYTES: Int = 128 * 1024

    /**
     * How far one class may grow the pool: the buffers its peak need holds at once. The most any test needs, measured, is the
     * 33 MB buffer `PoolHitSizesTests` asks the pool for, which grows it by 16.8 MB on top of the 16 MB reserved at the start;
     * 32 MiB is that with room, and a class that needs more says so in [GROWTH_ALLOWED].
     */
    const val MAX_GROWN_BYTES: Int = 32 * 1024 * 1024

    /**
     * The classes that keep more than [MAX_KEPT_BYTES] because the library does: `Staging`, the pool every link joins a frame that
     * spans reads in, keeps the largest buffer it was given warm for the next one (a 6 to 8 MiB frame here). It is a production
     * pool with no way to empty it from outside, so these classes cannot give it back. On wasm the buffer stays for the life of
     * the module; trimming it would cost every large frame an allocation (4 to 8 MB: 40 ns to 160 us measured on the JVM), and
     * is the owner's call.
     */
    private val KEPT_ALLOWED: Map<String, Int> =
        mapOf(
            "UnreadBoundTests" to 8 * 1024 * 1024 + MAX_KEPT_BYTES,
            "ScopedUnreadOverScriptedChunksTests" to 8 * 1024 * 1024 + MAX_KEPT_BYTES,
        )

    /**
     * The classes whose peak is more than [MAX_GROWN_BYTES] by what they test, each with the reason. The pool's memory is never
     * given back, so each of these is a size the whole module's tests then have in hand.
     */
    private val GROWTH_ALLOWED: Map<String, Int> =
        mapOf(
            // Feeds a maximal close capsule one byte a read, each read holding a 64 KiB buffer of the library's default pool until
            // the capsule is whole: about a thousand at once, which is what the test says the default pool counts exactly.
            "OutstandingCounterTests" to 64 * 1024 * 1024,
        )

    const val GUARD_TEST: String = "wasmLinearMemoryGuard"

    /** Gives back the idle runs of the shared pool; a run that is out stays out, and so does the slab it came from. */
    fun settle() = BufferPool.io.trim(ByteCount.ZERO)

    fun kept(): Int = LinearMemoryAllocator.getAllocationStats().let { it.totalAllocated - it.freeListBytes }

    /** Idle runs the shared pool holds. Right after [settle] these are only the ones in a slab with a run still out. */
    fun idle(): Int = BufferPool.io.stats().currentPoolSize

    fun pool(): Int = LinearMemoryAllocator.getAllocationStats().poolBytes

    /** The failure for a class that kept [keptBytes] and grew the pool by [grownBytes], or empty if it is within its bound. */
    fun verdict(
        suite: String,
        keptBytes: Int,
        grownBytes: Int,
        runsOut: Int,
        worst: String,
    ): String {
        val problems = ArrayList<String>(2)
        val keptBound = KEPT_ALLOWED[suite] ?: MAX_KEPT_BYTES
        if (keptBytes > keptBound) {
            problems += "kept $keptBytes bytes of wasm linear memory (bound $keptBound): unreleased buffers"
        }
        if (runsOut > 0) {
            problems += "left a run of the shared pool out ($runsOut more idle runs in a slab that cannot go back)"
        }
        val growthBound = GROWTH_ALLOWED[suite] ?: MAX_GROWN_BYTES
        if (grownBytes > growthBound) {
            problems += "grew the wasm linear memory pool by $grownBytes bytes (bound $growthBound)"
        }
        if (problems.isEmpty()) return ""
        return "$suite ${problems.joinToString(" and ")}. Tests that kept the most: $worst. " +
            "A fixture that allocates must release what it took (BufferPool.clear(), PlatformBuffer.freeNativeMemory(), " +
            "TrackingBuffers.releaseAll()); linear memory is not garbage collected."
    }
}

@JsFun(
    """(settle, idle, kept, pool, verdict) => {
  const orig = console.log.bind(console);
  const suites = [];
  const field = (line, key) => {
    const m = new RegExp(key + "='((?:[^'|]|\\|.)*)'").exec(line);
    return m ? m[1] : '';
  };
  const esc = (s) => s.replace(/\|/g, '||').replace(/'/g, "|'").replace(/\n/g, '|n').replace(/\r/g, '|r').replace(/\[/g, '|[').replace(/\]/g, '|]');
  console.log = (...args) => {
    const line = args.length === 1 && typeof args[0] === 'string' ? args[0] : '';
    const m = /^##teamcity\[(\w+) /.exec(line);
    if (m) {
      const type = m[1];
      const name = field(line, 'name');
      const top = suites[suites.length - 1];
      if (type === 'testSuiteStarted') {
        settle();
        suites.push({ name, kept: kept(), idle: idle(), pool: pool(), tests: 0, leaks: [] });
      } else if (type === 'testStarted' && top) {
        top.tests++;
        top.t0 = kept();
        top.tn = name;
      } else if (type === 'testFinished' && top) {
        const d = kept() - top.t0;
        if (d > 0) top.leaks.push({ name: top.tn, d });
      } else if (type === 'testSuiteFinished' && top) {
        suites.pop();
        if (top.tests > 0) {
          settle();
          const k = kept() - top.kept;
          const g = pool() - top.pool;
          const out = idle() - top.idle;
          const worst = top.leaks.sort((a, b) => b.d - a.d).slice(0, 5).map((l) => l.name + ' (' + l.d + ' B)').join(', ') || 'none individually';
          if (k !== 0 || g !== 0 || out !== 0) orig('WASMMEM ' + top.name + ' kept=' + k + ' grown=' + g + ' runsOut=' + out + ' tests=' + top.tests);
          const why = verdict(top.name, k, g, out, worst);
          if (why) {
            const flow = field(line, 'flowId');
            const tail = flow ? " flowId='" + flow + "'" : '';
            orig("##teamcity[testStarted name='wasmLinearMemoryGuard'" + tail + ']');
            orig("##teamcity[testFailed name='wasmLinearMemoryGuard' message='" + esc(why) + "' details='" + esc(why) + "'" + tail + ']');
            orig("##teamcity[testFinished name='wasmLinearMemoryGuard'" + tail + ']');
          }
        }
      }
    }
    orig(...args);
  };
}""",
)
private external fun install(
    settle: () -> Unit,
    idle: () -> Int,
    kept: () -> Int,
    pool: () -> Int,
    verdict: (String, Int, Int, Int, String) -> String,
)

@EagerInitialization
private val installedGuard: Unit = start()

private fun start() {
    // The pool's first reservation (16 MB) is made by the first allocation of the module; make it here, before any class, so it
    // is not charged to whichever class happens to allocate first.
    BufferFactory.Default.allocate(1.bytes).freeNativeMemory()
    install(
        WasmLinearMemoryGuard::settle,
        WasmLinearMemoryGuard::idle,
        WasmLinearMemoryGuard::kept,
        WasmLinearMemoryGuard::pool,
        WasmLinearMemoryGuard::verdict,
    )
}
