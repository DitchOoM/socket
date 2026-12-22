package com.ditchoom.api.proto

/** An origin an API may exchange requests and answers with. */
interface HttpExchange

/** An origin that carries lanes. */
interface StreamLanes

/** An origin that carries lanes whose messages travel as datagrams. */
interface DatagramLane

/** An origin that redelivers a lane's messages until the peer takes them. */
interface Redelivery

/** An origin that resumes a lane the peer ended. */
interface Resumable
