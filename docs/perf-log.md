# Performance log

What was tried for speed and memory, what it measured, and what became of it, newest first. Rejected ideas stay, so nobody repeats them.

**How to add to it.** A commit that changes speed or memory carries its numbers in its message, and one entry here:

    Perf: <case> <old> -> <new> (<change>), <case> ...; <clear | within noise>
    Rig: <machine class, JDK, loopback or network, rounds>; base <sha>, new <sha>

A change is *clear* when the old and new rounds' ranges don't overlap; otherwise it is *noise*. Negative results are entries too.
Say what was not measured. No host names, addresses or serial numbers.

Unless an entry says otherwise: Apple silicon desktop Mac, loopback, JDK 25, one QUIC connection, client and server in separate
processes, rounds interleaved. "1000 streams" is 64-byte messages echoed on 1000 streams; "bulk 64" is 64 streams sending at once.

## 2026-12-08: a connection's loop thread as a coroutine dispatcher (a7/dispatcher, prototype)

Tried: `withContext(connection.dispatcher)` (a handler lane run by the connection's own loop thread after each pass) on the client, a
server option that runs handlers there, both, and `QuicStreamReceiver.onBytes` on workers and on the loop thread. One connection,
two JVMs, FFM both ends, 4 interleaved rounds, medians [min..max].

| cell | today (workers) | client dispatcher | server on loop | both | onBytes, workers | onBytes, loop |
|---|---|---|---|---|---|---|
| rr p50 us | 71 [61..136] | 56 [52..97] | 81 [50..114] | 42 [41..80] | 64 [64..142] | 42 [38..82] |
| perreq p50 us | 166 [143..351] | 164 [130..321] | 183 [129..236] | 126 [102..240] | 313 [144..420] | 149 [95..216] |
| many msgs/s | 91.8k [78.5k..97.0k] | 105.7k [91.5k..170k] | 86.9k [75.9k..98.1k] | 130.7k [91.8k..159k] | 115.7k [101k..172k] | 136.6k [119k..175k] |
| bulk1 MiB/s | 1500 [1331..1587] | 1556 [1172..1661] | 1880 [1327..2036] | 1695 [1588..1921] | 1598 [1108..1621] | 1650 [1372..1892] |
| bulk64 MiB/s | 1433 [1271..1569] | 1572 [1382..1657] | 1300 [1219..1369] | 1749 [1482..1789] | 1403 [1017..1571] | 1439 [990..1586] |

Context switches per round trip (client + server, a wake-up proxy): rr 3.8 + 3.7 today, 1.1 + 1.0 both. Client CPU per message in `many`:
20 us today, 6 us both. Allocation per round trip: 385 B on the suspend path (today and dispatcher), 0 B with `onBytes`.
Result, by the no-overlap rule: clear are context switches and client CPU per message (rr 35 -> 18..35 us, many 20 -> 6 us) with both
ends on the dispatcher; every latency and rate row overlaps its base (rr p50 -41% in the median, but one loaded round of 136 us on the
base overlaps), so those are noise by the rule, though 4 of 4 rounds of rr and many pointed the same way for both ends. The earlier bulk64 -30%
(a6/one-thread-proto) did not reproduce: server-only is -9% (ranges overlap) on FFM and -5% on JNI, and the server loop thread was 28% busy.
Not measured: a second connection on the same loop, a blocking handler, Linux, a real link, retained memory.

## 2026-12-08: the final alpha06 against alpha05, JVM TCP, TLS, HTTP/1.1 and HTTP/3

Base v5.0.0-alpha05, new 066b676bc. A Linux machine, JDK 25, loopback, client and peer in separate processes, 8 rounds (16 for the TCP/TLS round trip and the HTTP/1.1 TLS bulk), interleaved, the same build run twice as a control.

| Case | Speed | CPU | Allocation |
|---|---|---|---|
| TCP round trip 64 B, plain | p50 -0.4% (noise) | -0.5% (noise) | 1312 -> 1400 B (+6.7%, clear) |
| TCP round trip 64 B, TLS | p50 +0.6% (noise) | +2.3% (noise) | -1.0% (clear) |
| TCP 64 connections, plain | -2.9% (noise) | +2.9% (noise) | +6.7% (clear) |
| TCP bulk down, plain / TLS | +2.1% / +0.3% (noise) | noise | -0.3% (noise) / -0.9% (clear) |
| TCP bulk up, plain / TLS | +2.0% / +0.7% (noise) | +3.8% / +3.6% (noise) | +14.3% / +3.2% (clear) |
| HTTP/1.1 TLS, 1 KiB, 1 and 64 callers | same (noise) | +0.9% / +2.2% (noise) | same |
| HTTP/1.1 TLS bulk 32 MiB | -2.6% (noise) | +2.8% (noise) | same |
| HTTP/3 single / 64 streams / bulk | same (noise) | +0.9% / +1.7% / -0.3% (noise) | +3.9% / +4.2% / +4.5% (clear) |

Nothing in this table is slower (raw QUIC streams were measured later: a new stream per request is 18% slower, p50 191 -> 225 us, CPU +24%, cause being traced). The two leanings seen on the older build (HTTP/1.1 TLS bulk -6% rate, TLS round trip +7% p50) are gone. Allocation of the deprecated read() path is higher; the new read{} allocates 45% less per plain round trip (722 B) and 99% less on bulk up. Not measured: macOS, Android, native Linux, connect-heavy cases; the last 32 B a round trip came with the native Linux fixes (e3960fda1).

## 2026-12-08: an encoder's skipped bytes are zeroed on TCP/TLS (security fix)

Base 4784b3259. Nanoseconds to encode one message into a pooled buffer, no network.

| Version | 16 B | 100 B | 1 KB | 64 KB | Outcome |
|---|---|---|---|---|---|
| Base | 10.2 | 13.9 | 74.6 | 4,060 | |
| Wipe the buffer before every encode | 970 | 490 | 553 | 11,700 | Rejected: too slow |
| Zero a gap only as it opens (771524840) | 10.8-12.5 | 15.8 | 79.0 | 4,152 | Merged |

The two changes were measured in separate runs, whose bases agree to within about 5%.
Many threads encoding 100 B nonstop: at 8 threads, 2,300-2,500 ns before and 2,750-2,900 after. The shared pool is nearly all of
that (one thread: 13 ns). Not measured over real TCP connections.

## 2026-12-08: memory of QUIC streams, second try, the send limits (84492d642)

Base 4784b3259, 4 rounds. 64 KiB of unsent data per connection, growing to 1 MiB; buffers returned after 20 ms of quiet.

| Case | Speed | Sender CPU | Allocation |
|---|---|---|---|
| Bulk 1 | same | +3% (noise) | -3.5% (clear) |
| Bulk 4 | -3% (noise) | +3% (noise) | -8.5% (clear) |
| Bulk 64 | **-12% (clear)** | **+27% (clear)** | **+61% (clear)** |
| 1000 streams | **-11% (clear)** | **+6% (clear)** | +6% (noise) |
| 1 stream round trip | p50 +0.8% (noise) | +4.5% (clear) | same |

Rejected: busy streams pay for what only idle or stuck ones save.

## 2026-12-08: memory of QUIC streams, first try (99159d6f3)

An idle stream gives its buffers back at once (ad0e03500), and a connection holds at most 1 MiB of unsent data (99159d6f3).

Memory, 1000 idle streams, KiB a stream, base bb5be5a6c, 3 runs, after a forced GC:

| | Buffers | Heap |
|---|---|---|
| Server | 80.0 -> 4.1 | 2.7 -> 1.9 |
| Client | 80.0 -> 1.0 | 1.9 -> 1.1 |

Speed, over Thunderbolt between two Macs with 9000-byte packets, 4 rounds:

- 1000 streams: about -10% speed and +18% server CPU (clear), from giving buffers back.
- Bulk 64: +28% sender CPU and 14.0k -> 44.0k bytes allocated per MiB (clear), from the 1 MiB limit.
- Bulk 1 and the 1-stream round trip: same.

Rejected as it is: the memory is worth having, the slowdown is not.

**Why, from traces (loopback):**

- 1000 streams: buffers are taken and returned per message; the pool keeps 256 spare, up to 908 are out at once, so it allocates and
  zeroes new 64 KiB buffers (about 11% of Java samples).
- Bulk 64: senders slept more often than on the base (18,852 against 5,292 recorded; the traces lost part of their window, so the
  ratio is rough).
- Also on the base: with 1000 streams the sender's workers wake about once a message, about 26% of its connection thread's samples;
  copying is 7-10% of samples in bulk 64.
- Found later in the same traces: about one packet a message with 1000 streams. quiche 0.30 puts one stream's data in a packet.
- **Trace trap:** System Trace dropped most of its window while another process made 3 million system calls. Look for time gaps before
  working out a rate; shares of samples are still good.

**Open:** over Thunderbolt one connection's bulk speed falls as streams are added, on the base too: 1,133 / 615 / 503 MiB/s at
1 / 4 / 64. Loopback doesn't show it.
