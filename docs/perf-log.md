# Performance log

What was tried for speed and memory, what it measured, and what became of it, newest first. Rejected ideas stay, so nobody repeats them.

**How to add to it.** A commit that changes speed or memory carries its numbers in its message, and one entry here:

    Perf: <case> <old> -> <new> (<change>), <case> ...; <clear | within noise>
    Rig: <machine class, JDK, loopback or network, rounds>; base <sha>, new <sha>

A change is *clear* when the old and new rounds' ranges don't overlap; otherwise it is *noise*. Negative results are entries too.
Say what was not measured. No host names, addresses or serial numbers.

Unless an entry says otherwise: Apple silicon desktop Mac, loopback, JDK 25, one QUIC connection, client and server in separate
processes, rounds interleaved. "1000 streams" is 64-byte messages echoed on 1000 streams; "bulk 64" is 64 streams sending at once.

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

## 2026-12-08: several streams' STREAM frames in one packet (quiche `send_single`), EXPERIMENT, not merged

quiche 0.30 writes one STREAM frame per packet; with 1000 streams that is about one packet a message. The patch
(`patchQuicheStreamFramesArePacked`) lets the loop go on to the next flushable stream while the packet has room.

**Loopback, 1000 streams x 64 B ("many"), FFM, laptop, 3-5 rounds:** 178k -> 299k messages/s (+68%, clear); client CPU 12.3 -> 9.1 us
and server CPU 5.5 -> 2.1 us a message; packets a message 1.00 -> 0.008. One stream's round trip (rr) is unchanged (p50 54 us, p99
64 us, 2 packets). On the Studio (JNI) the same cell went 82k -> 139k.

**Gated by packets in flight (pack only at 32 or 64 or more in flight):** many 290k / 282k (+63% / +59%); a small set (50 streams)
sends as before. A trigger on bytes waiting (1-4 packets' worth) does not fire where it matters and gets nothing under congestion.

**Congested path (10 Mbit/s, 25-packet tail-drop queue, 25 ms each way), 1000 streams:** p50 363 -> 136 ms, p99 1045 -> 347 ms,
2.4k -> 7.8k messages/s (clear): base floods the queue with 100-byte packets (4,500 lost, cwnd 21 KB).

**Cost, not fixed:**
- iid loss 0.5% each way, 1000 streams: messages over 90 ms 1.0% -> 3.7% (always pack) / 6.9% (i32) / 10.5% (i64); p90 65 -> 81-91 ms;
  p50 equal. Loss is found by the time threshold instead of the 3-packet threshold (client: 2148 / 6 packet / time detections in base,
  114 / 1 packed). Median cwnd 220 KB (base) vs 61 KB (packed) in the same runs.
- Always packing 50 small streams adds 2-3 ms at 0% loss and under congestion. The 64-in-flight trigger does not pack there.
- Scaling CUBIC's growth by packet size (SOCKET_CUBIC_SCALE) did NOT change base's cwnd (219 KB) or its congested result: the theory
  that per-packet growth makes tiny packets inflate cwnd is not supported by that test.

Rig: laptop (arm64, 8 P-cores class), JDK 25, loopback and a user-space UDP emulator (delay, iid loss, 10 Mbit/s bottleneck);
Studio for the first runs. Base = same classes, same libquiche with packing off (SOCKET_PACK_MIN huge). Raw data and kit:
socket-bench/out/pack-streams-2026-12-08.
