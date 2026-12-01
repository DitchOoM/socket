# x5/early-data-5-0 — 4.x-shaped 0-RTT users → 5.0

| Test / user | Outcome |
|---|---|
| OptionVerdictTests (new) everyResumptionIsDecided… | NEW red test: ResumeWithEarlyData with an unlisted session protocol → OptionVerdict.Refused(EarlyDataProtocolNotOffered) |
| EarlyDataAlpnAndLimitVirtualTests.earlyDataForAProtocolTheOptionsDoNotListIsAnsweredRefusedBeforeAnyNameIsResolved | NEW red test: connectQuicOnCore answers QuicConnect.Refused, no name resolved |
| EarlyDataAlpnAndLimitVirtualTests.earlyDataForAProtocolTheOptionsDoNotListFailsBeforeAnyRouteIsAsked | PORTED: coreConnect raises QuicRefusedException(EarlyDataProtocolNotOffered), not the deleted exception |
| EarlyDataAlpnAndLimitVirtualTests (other two) | PORTED: 0-RTT block uses openStream(): StreamOpen<QuicStream> |
| EarlyDataReplayVirtualTests (3) | PORTED: block writes on 5.0 QuicStream / QuicSendStream; replay-on-rejection asserted on the 5.0 stream |
| CoreResumptionVirtualTests, CoreServerCheckVirtualTests, UniStreamVirtualTests, ZeroRttLimitsVirtualTests | PORTED (5.0 stream verbs in the block) |
| CoreCandidateRaceTests, CorePeerClosesAtOnceTests, CoreEarlyFlightTests, CoreEarlyDataServerTests | PORTED (5.0 stream verbs in the block) |
| EarlyDataServerTestSuite (JVM/Apple/Linux members) | PORTED: the 0-RTT client is connectQuicOnCore (the 4.x engine no longer sends 0-RTT); server under test unchanged |
| QuicConnectRaceTests.aConnectRefusedForItsOwnArguments… | PORTED: the refused argument is QuicRefusedException |
| QuicInteropClient zeroRtt | PORTED (mechanical): early streams are 5.0; reads use the client's existing receive() |
| JvmHttp3EarlyDataTest | PORTED: the 0-RTT client is connectQuic; responses read on QuicReceiveStream |
| FinCutShortVirtualTests, CoreByteStreams users | UNCHANGED: CoreStream/CoreSendOnlyStream moved from production into the coreTest helper |
