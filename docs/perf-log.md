# Performance log

What was tried for speed and memory, what it measured, and what became of it, newest first. Rejected ideas stay, so nobody repeats them.

**How to add to it.** A commit that changes speed or memory carries its numbers in its message, and one entry here:

    Perf: <case> <old> -> <new> (<change>), <case> ...; <clear | within noise>
    Rig: <machine class, JDK, loopback or network, rounds>; base <sha>, new <sha>

A change is *clear* when the old and new rounds' ranges don't overlap; otherwise it is *noise*. Negative results are entries too.
Say what was not measured. No host names, addresses or serial numbers.

Unless an entry says otherwise: Apple silicon desktop Mac, loopback, JDK 25, one QUIC connection, client and server in separate
processes, rounds interleaved. "1000 streams" is 64-byte messages echoed on 1000 streams; "bulk 64" is 64 streams sending at once.

## 2026-12-08: a client keeps its PTO backoff until the server validated its address (RFC 9002 §6.2.1)

Base 9ec4e9b83. Deterministic handshake replays (core client and server, virtual time, 15 ms each way, `HandshakePacing.Adaptive`), 200 seeds
a case, time to the client's handshake completing. No network, so no throughput or CPU figure.

| Loss (to server / from server) | Completed | p50 / p90 / p99 / max (ms), old = new |
|---|---|---|
| 10 / 10 % | 200 / 200 | 45 / 285 / 765 / 1734 |
| 20 / 20 % | 200 / 200 | 120 / 765 / 1725 / 2724 |
| 30 / 30 % | 200 / 200 | 285 / 840 / 2724 / 3645 |
| 10, 20, 30 / 0 % | 200 / 200 each | old = new in every column |
| 0 / 10, 20, 30 % | 200 / 200 each | old = new in every column |
| 10 / 10 %, `Rfc9002` prior | 200 / 200 | max 3282 -> 3387, others equal (one seed, +105 ms) |

A server that acknowledges every Initial and never answers: 80 packets in 20 s at a steady 241 ms before, a doubling gap after
(20 s of the kwik `handshakecorruption` shape, sealed acknowledgements). Outcome: no change to any lossy handshake measured; the one
seed that moved is within what an `Rfc9002` prior changes. Not measured: a real peer that acknowledges Initials slowly, and loss above 30 %.
A client that has taken n PTO expiries without a Handshake or 1-RTT acknowledgement now waits 2^n of its PTO, where it waited one;
the 10 s handshake bound still ends it.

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
