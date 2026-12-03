# X5 step 15: interop and harness lanes on the core

Every 4.x test or endpoint path in scope, and what became of it on 5.0. PORTED = the same behaviour on the 5.0 API
(`connectQuic`/`serveQuic` block forms on the core, `connectQuicOnCore`/`serveQuicOnCore` inside the module).

## Interop endpoint (A)

| 4.x | Status |
|---|---|
| `QuicInteropEndpoint` server (`withQuicServer` + `connections { streams() }`) | PORTED: `serveQuicOnCore` block form, `handleConnections` + `handleStreams` (`serveInteropConnection`) |
| `QuicInteropEndpoint` warm-up (4.x server + client) | PORTED: core server + the core client |
| `QuicInteropClient` (`withQuicConnection`, `openStream`, `QuicScope.sessionTicket`) | PORTED: `connectQuicOnCore` block form, `openStream { }` per request, ticket from a supplied `QuicSessionCache` |
| `QuicInteropClient` 0-RTT (`ResumeWithEarlyData` + `QuicByteStream` reads) | PORTED: same offer; the early block's streams are still `QuicEarlyDataScope`'s `QuicByteStream`, the one public 0-RTT surface |
| `QuicInteropClient` `-migrating` (`QuicScope.migrate()`, `MigrationResult`) | PORTED: `ClientParts.migrate` toward the wildcard (optional move), outcome from the carrying socket and path marks (`CoreMoves.kt`); `MIGRATION-SUMMARY` keeps the words the gate reads |
| `NativeQuicInteropClient` / `AppleQuicInteropClient` / `LinuxQuicInteropClient` (K/N lanes) | PORTED: unchanged hosts, they run the shared client |
| (new) | `QuicInteropEndpointPairTests`: the endpoint pair over loopback for handshake, transfer, multiconnect, resumption, zerortt, migrating transfer |

## Harness and interop lanes (B)

| 4.x test | Status |
|---|---|
| `QuicHarnessIntegrationTests.harness_handshake_completesSuccessfully` | PORTED (asserts the negotiated ALPN) |
| `QuicHarnessIntegrationTests.harness_openStream_returnsOpenStream` | PORTED (`openStream { it.id }`) |
| `QuicHarnessIntegrationTests.harness_multipleStreams_haveDistinctIds` | PORTED |
| `QuicHarnessIntegrationTests.harness_writeToStream_succeeds` | PORTED (`StreamWrite.Written`) |
| `QuicHarnessIntegrationTests.harness_writeAndRead_serverResponds` | PORTED, tightened: the echo must equal the payload, read to FIN |
| `QuicHarnessIntegrationTests.harness_datagram_roundTrip` | PORTED (`datagrams.send` / `receive`) |
| `QuicHarnessIntegrationTests.harness_acceptStream_receivesServerInitiatedStream` | PORTED (`handleStreams` with `IncomingStreams.Accept`) |
| `QuicPublicEndpointInteropTests.connectsToPublicQuicEndpoints_orSkips` | PORTED; a failure inside the block now fails the test (only `NotConnected` skips) |
| `QuicIntegrationTests.connectionTimeout_onUnreachableHost` | PORTED, tightened: asserts `NotConnected` and that the block never ran (found the core bug below) |
| `QuicImpairedHarnessTests.aCleanRelayRoundTripsAStream` | PORTED |
| `QuicImpairedHarnessTests.aStreamSurvivesLossOnTheClientToServerLeg` | PORTED |
| `QuicImpairedHarnessTests.aStreamSurvivesLossOnBothLegs` | PORTED |
| `QuicEchoTestServer` + `echoConnection` (harness peer) | PORTED: `serveQuicOnCore` + `handleConnections(::echoConnection)`; every stream echoed for the connection's life |
| `AndroidQuicConnectivityTests.connectToLocalServer` | PORTED (compiles; runs only on a device lane) |
| `AndroidQuicConnectivityTests.echoOverQuic` | PORTED |
| `AndroidQuicConnectivityTests.streamSurvivesActiveMigration` | PORTED via `echoAcrossAMove` (ClientParts move); JVM twin `CoreActiveMoveEchoTests.aStreamEchoesAcrossAMoveToAFreshPort` |
| `AndroidQuicMigrationTests.connectionSurvivesTemporaryNetworkLoss` | PORTED |
| `AndroidQuicMigrationTests.connectionTimesOutOnProlongedLoss` | PORTED: the end is read as `ConnectionEnded(IdleTimeout)` from the stream; `MigrationPolicy.Forbidden` so the silence rebind does not answer first |
| `AndroidQuicMigrationTests.dataFlowResumesAfterNetworkRecovery` | PORTED |
| `AndroidQuicMigrationTests.connectionWithHighLatency` | PORTED, tightened: echoes through the latency instead of a write alone |
| `AndroidQuicMigrationTests.airplaneModeToggle` | PORTED |
| `AndroidQuicTests.withQuicConnectionThrowsOnUnreachableHost` | PORTED as `aConnectToAnUnreachableHostAnswersNotConnected` |
| `AndroidQuicLoopbackTests.streamSurvivesActiveMigrationToLoopbackAlias` | PORTED via `echoAcrossAMove` toward 127.0.0.2; JVM twin `CoreActiveMoveEchoTests.aStreamEchoesAcrossAMoveToALoopbackAlias` |
| `HarnessEndpoints` | KDoc only (no 4.x call) |

## Core bugs found (red on 3ddc07fce, fixed, mutation-proven)

| Test (red on base) | Reason on base | Fix |
|---|---|---|
| `CoreConnectTimeoutTests.aHandshakeTheConnectsTimeoutCutsShortIsAnsweredAsAHandshakeTimeout` | the connect's timeout ran as an edge `withTimeout`, a second handshake deadline; a handshake it cut short escaped `connectQuic` as `TimeoutCancellationException` | the client's handshake rule bounds the handshake at the nearer of the policy's bound and the connect's timeout; the connection owns the one deadline and ends `HandshakeTimedOut(progress)` |
| `CoreEarlyFlightTests.everyStreamTheEarlyBlockWritesArrivesAsEarlyData` (server half) | the demux dropped the 0-RTT datagrams of a first flight whose Initial waited in the admission backlog | long-header datagrams for no connection wait behind the held Initials and are routed once the connection exists |
| `CoreEarlyFlightTests.everyStreamTheEarlyBlockWritesArrivesAsEarlyData` (client half) | a client's 0-RTT flight was paced past the handshake's completion into 1-RTT | the pacer lets a client's datagrams go at once while quiche sends early data (`EarlyFlight`); asked until it says not |
| `TicketAtCompletionVirtualTests.aTicketPresentWhenTheHandshakeCompletesIsHandedUp` | a ticket already in quiche when the handshake completed (picoquic sends it at 0.5-RTT) was taken before the completion report and dropped by the edge | in the completing serve the ticket and token are taken after the report |
| `CoreEarlyDataServerTests.aListenerHandlerAnswersAReplaySafeEarlyStreamBeforeTheHandshakeCompletes` | the public `QuicListener` waited for the handshake to complete before offering a connection the server had offered at its client's accepted 0-RTT, so `markReplaySafe()` could not answer in the first flight (our-server msquic zerortt: msquic's DPLPMTUD had an extra RTT for a second probe per connection) | the listener builds the public connection from the handshake facts the server settled at the accepted 0-RTT, without waiting; one that ended unestablished before it was taken is still skipped |

Interop cells these explain (record run 46655435595): our-client zerortt against every peer, our-server zerortt against
msquic, our-client picoquic resumption. our-client xquic amplificationlimit failed at the core's default 10 s handshake
bound, which the interop endpoint no longer sets (`HandshakePolicy.UntilClosed`, as the 4.x endpoint ran).
