# Performance log

What was tried for speed and memory, what it measured, and what became of it, newest first. Rejected ideas stay, so nobody repeats them.

**How to add to it.** A commit that changes speed or memory carries its numbers in its message, and one entry here:

    Perf: <case> <old> -> <new> (<change>), <case> ...; <clear | within noise>
    Rig: <machine class, JDK, loopback or network, rounds>; base <sha>, new <sha>

A change is *clear* when the old and new rounds' ranges don't overlap; otherwise it is *noise*. Negative results are entries too.
Say what was not measured. No host names, addresses or serial numbers.

Unless an entry says otherwise: Apple silicon desktop Mac, loopback, JDK 25, one QUIC connection, client and server in separate
processes, rounds interleaved. "1000 streams" is 64-byte messages echoed on 1000 streams; "bulk 64" is 64 streams sending at once.

## 2026-12-08: a stream per request, the read that kept nothing no longer wakes the loop

Base v5.0.0-alpha05 and 066b676bc, new = 066b676bc plus the fix. A Linux machine, JDK 25 (FFM both ends), loopback, client and peer in separate processes, 2 to 3 interleaved rounds of 4 windows; the build before the unified QUIC verbs (9f216cb3b) measured beside them.

The cause: the unified read asks for its bytes "kept", and when the stream's data and FIN arrive together the read is lent them as the stream's last. A kept read's return handed the loop the buffer to settle, so the loop thread was woken (eventfd write and read) once a request, on the client and on the peer. The fix settles it from the thread the read was made on when that thread may enter the connection (a main thread still hands it to the loop). A first try that skipped the settle was rejected: it left the 64 KiB buffer and the stream-table entry until another read, a close or the connection's end. System calls on the client per request: writes and reads 1.0 -> 2.0 (alpha05 1.0), futex 14.6 -> 17.8.

| Stream per request, 64 B echoed to FIN | alpha05 | 066b676bc | fixed |
|---|---|---|---|
| p50 | 194 us | 222 us (+14%, clear) | 179 us (-8% against alpha05, clear) |
| rate | 4899 /s | 4290 /s | 5220 /s |
| CPU client / peer | 112 / 92 us | 135 / 114 us | 121 / 98 us |
| allocation client / peer | 3259 / 2998 B | 3552 / 3192 B | 3595 / 3192 B |

1000 streams, the 64 B round trip on one stream, bulk 1 and bulk 64 against 066b676bc: same (noise).

Left over: CPU is still about +7% and allocation +10% against alpha05 for a stream per request, spread over the per-stream scope of the new reads and sends (the read scope, its lease, the sender's frames); not chased here. Not measured: JNI, other hosts, JDK 17/21.

Also seen, not fixed: the lease table gives each new link the next of 16 stripes, and a stripe with no free slot doubles the table, so a process that opens 16 links holds about 500k slots (about 28 MB allocated in the profile).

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
