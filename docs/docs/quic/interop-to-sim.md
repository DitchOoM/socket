---
sidebar_position: 5
title: Interop Cell to Simulation
---

# From a failed interop cell to a local, repeatable test

The QUIC interop gate runs our endpoint against other implementations through the interop runner's network simulator
(handshakeloss, handshakecorruption, ...). When a cell fails, `scripts/interop-to-sim` turns the cell's packet captures into a
**schedule**, written as one `socket-recording v5` file (the repository's one recording format, labelled SYNTHETIC: no payload, no address): what the network did to each datagram. A test replays that schedule between our own client and our own server on
a virtual clock, with quiche's random draws pinned, so the same schedule gives the same run every time.

```
scripts/interop-to-sim 50719209450 our-server/quiche/handshakeloss --install
INTEROP_SCHEDULE=build/interop-to-sim/our-server-quiche-handshakeloss.rec \
  ./gradlew :quic-quiche:jvmSimTest --tests '*InteropScheduleFileTests*'
```

`scripts/ci-red <run-id>` prints this command under every gating interop cell (REGRESSION, NEW, MISSING, STALE). The first form
downloads the cell's `interop-logs-*` and `interop-results-*` artifacts with `gh`; the second form,
`scripts/interop-to-sim <cell dir> <direction>/<peer>/<test> [--results DIR]`, converts a cell you already have. `--install`
keeps the recording (`<name>.rec`) as a test resource and writes the cell's test (`Interop<Name>Tests`, next to the other condition replays); both
are committed. The tests run in `:quic-quiche:jvmSimTest` (they are in the `replay.conditions` group of `seededTests`).

## What the converter reads

Per cell the artifacts hold our sqlog/qlog, keylogs, `endpoint.jfr` and two captures of the simulated link:
`sim/trace_node_left.pcap` (the client's side) and `sim/trace_node_right.pcap` (the server's side). **The simulator writes no log of
its own decisions**, so the captures are the only exact record of them. A datagram seen leaving one side and not arriving on the
other was dropped; one that arrives byte for byte was delivered, with the delay the two timestamps show. Datagrams are paired by
payload, in sending order. Only UDP payloads matter: no address or port is written, a connection is the ordinal of its flow.

Corruption: the simulator applies it where neither capture sees it. In the handshakecorruption cell run 50719209450, none of the
~1000 datagrams arrived changed; the corrupted ones are simply absent from the receiving capture, so they show as `dropped`. The
`corrupted` fate (arrived with bytes changed) exists in the format for captures that do show it.

## The recording

The capture reader writes the schedule text below as the converter's input (`build/interop-to-sim/<name>.isched`, never committed). The
Kotlin converter (`InteropScheduleToV5Test`, run by the script through Gradle) writes the recording, because only `recordConformance`
writes the SYNTHETIC label, and its scrubber runs over the file. The recording holds a session `cell/1` (our end, the source, the runner's
result) and a session `udp/<n>` per connection, whose facts are the datagrams in sending order, each stamped with its send time:
`udp/sent-c2s` or `udp/sent-s2c` (the packet kinds as text, the size), then `udp/delivered` (the delay), `udp/dropped`, or
`udp/corrupted` (the delay, the first changed offset) and `udp/corrupted-bytes` (the count). `--text-only` stops at the text (no Gradle).

## The schedule text, version 1 (the converter's input)

Plain text, UTF-8, one record per line, `#` starts a comment line. The first line is exactly `interop-sim-schedule 1`; a reader
refuses any other version.

```
interop-sim-schedule 1
cell <direction>/<peer>/<test> runner-result=<succeeded|failed|unsupported|unknown>
source <free text, no addresses>
ours <client|server>
connections <n>
connection <k> datagrams=<n> delivered=<n> dropped=<n> corrupted=<n> unmatched-arrivals=<n>
d <c2s|s2c> <ordinal> t=<us> size=<bytes> shape=<kinds> <fate>
```

* `ours` is the end our endpoint played in the cell. The replay runs ours on both ends (below).
* `connection` opens a connection; its datagram lines follow in the order they were sent. `t` is microseconds from that
  connection's first datagram, taken on the sending side's capture.
* `ordinal` counts datagrams per direction from 1. **Fates are applied by this order, not by time.**
* `shape` is the coalesced packets' kinds read from their unprotected headers: `I` Initial, `Z` 0-RTT, `H` Handshake, `R` Retry,
  `V` version negotiation, `1` short header, `?` unreadable, comma separated.
* `<fate>` is one of
  * `delivered at=<us>`: arrived at `at` (same clock as `t`); the delay is `at - t`.
  * `dropped`: never arrived.
  * `corrupted at=<us> first=<byte offset> bytes=<count>`: arrived with `count` bytes changed, the first at `first`.
* `unmatched-arrivals` counts datagrams that arrived without a matching send (duplicates, a capture cut short); a clean cell has 0.

## How the replay works

`ConditionReplay` (already used for walk recordings) runs a real core client and a real core server on one thread and one virtual
clock, quiche's clock included, and the loops' passes are driven by the replay, so there are no sleeps. `ConditionLink` normally
draws each datagram's loss and delay from a seeded random stream; given a `FateScript` it takes the next fate of that
direction instead. The client's n-th datagram gets the schedule's n-th client-to-server fate, the server's n-th gets the n-th
server-to-client fate; beyond the schedule's last, datagrams arrive after the schedule's median delay. Each connection of the cell
is replayed with its own seed (its ordinal) with quiche's draws pinned by `QuicheRandomPin`, and the test replays it twice and requires the two runs to
agree, so repeatability is asserted by every run.

The workload is the interop runner's transfer: one request, a 1 KiB reply. The generated test asserts the runner's own criterion
for the transfer tests: every connection of the cell completes its request. A cell whose connections do not complete shows up as a
red test locally.

Each run prints, per connection, how closely it followed the capture: datagrams sent versus captured, and in how many positions
the packet kinds agree (`same packet kinds in 9 of 11`). Read it before trusting a result.

## Fidelity: what this does and does not reproduce

* **It reproduces the network, not the peer.** In the interop the other end is another implementation (quiche's own binary, quinn,
  ngtcp2, ...). Here both ends are ours. Our client or server stands in for the peer, so its datagrams have different sizes, packet
  splits and timings than the real peer's. The schedule's fates are applied by order, so the n-th datagram that is lost in the
  replay is the n-th the real simulator lost, and not necessarily a datagram of the same content.
* **Peer quiche is the closest stand-in.** Our client and server are built on quiche, so against a quiche peer the congestion
  control, loss recovery and handshake pacing are the same code; what differs is our driver around it (datagram batching, timers,
  application behaviour) and quiche's example apps' own choices. Against any other peer, only the fates are shared.
* **Our own side is the thing under test.** For `ours server` cells, the server is our real server and the client is our client; a
  fault in our server that only a quiche client's behaviour triggers may not show. For `ours client` cells the same holds the other
  way round.
* **Not process-level behaviour.** The replay has no process, no SIGTERM, no container: a failure of the endpoint's teardown, the
  runner's timing, or the OS (sockets, GRO, the real clock) does not reproduce here. A cell that failed for such a reason replays
  green.
* **Rebind and migration cells are refused.** A rebind spreads one connection over several flows and the replay's link has one
  address per end; use `ConditionReplay`'s `rebinds` for those.
* Flows are connections: a flow with no Initial from its client (a late arrival after the capture started) is converted as
  it is and will not complete; the line counts in the header show it.
* The pairing is by payload and a time bound (a corrupted datagram arrives within 1 s of being sent); a capture of a link that
  reorders heavily or duplicates may pair badly, and `unmatched-arrivals` rises.

## Extending

A schedule for another test of the runner is `scripts/interop-to-sim <run> <direction>/<peer>/<test> --install`. A different
success criterion than "every connection completes its request" is a new method on `InteropCellReplay`; the generated test file is
a template in `interop-to-sim.py`.
