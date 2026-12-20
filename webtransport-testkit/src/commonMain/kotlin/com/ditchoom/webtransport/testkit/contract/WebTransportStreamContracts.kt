package com.ditchoom.webtransport.testkit.contract

import com.ditchoom.io.testkit.contract.BidiStreamContract
import com.ditchoom.io.testkit.contract.BidiStreamsContract
import com.ditchoom.io.testkit.contract.ContractFactory
import com.ditchoom.io.testkit.contract.ResettableSendStreamContract
import com.ditchoom.io.testkit.contract.StoppableReceiveStreamContract
import com.ditchoom.io.testkit.contract.UniStreamsContract
import com.ditchoom.webtransport.WebTransportAppErrorCode
import com.ditchoom.webtransport.WebTransportReceiveStream
import com.ditchoom.webtransport.WebTransportSendStream
import com.ditchoom.webtransport.WebTransportStream

// The io stream contracts, bound to a WebTransport session's streams: an engine subclasses each once with a factory of its own rigs.
// The 0-RTT suites (EarlyBidiStreamsContract, EarlyUniStreamsContract) are not bound: a session exists only after its CONNECT was
// answered, so none of its streams is ever early.

/** [BidiStreamContract] on a session's bidirectional streams. */
abstract class WebTransportBidiStreamContract(
    rigs: ContractFactory<WebTransportContractRig>,
) : BidiStreamContract(ContractFactory { rigs.create().bidiPair() })

/** [ResettableSendStreamContract] on a session's bidirectional streams, with the WebTransport application error code. */
abstract class WebTransportResettableSendStreamContract(
    rigs: ContractFactory<WebTransportContractRig>,
) : ResettableSendStreamContract<WebTransportAppErrorCode, WebTransportStream>(ContractFactory { rigs.create().resettablePair() })

/** [StoppableReceiveStreamContract] on a session's bidirectional streams, with the WebTransport application error code. */
abstract class WebTransportStoppableReceiveStreamContract(
    rigs: ContractFactory<WebTransportContractRig>,
) : StoppableReceiveStreamContract<WebTransportAppErrorCode, WebTransportStream>(ContractFactory { rigs.create().stoppablePair() })

/** [BidiStreamsContract] on a session's bidirectional openers. */
abstract class WebTransportBidiStreamsContract(
    rigs: ContractFactory<WebTransportContractRig>,
) : BidiStreamsContract<WebTransportStream>(ContractFactory { rigs.create().bidiConnection() })

/** [UniStreamsContract] on a session's unidirectional openers. */
abstract class WebTransportUniStreamsContract(
    rigs: ContractFactory<WebTransportContractRig>,
) : UniStreamsContract<WebTransportSendStream, WebTransportReceiveStream>(ContractFactory { rigs.create().uniConnection() })
