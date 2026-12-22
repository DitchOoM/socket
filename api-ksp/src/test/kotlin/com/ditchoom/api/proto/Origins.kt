package com.ditchoom.api.proto

/** An origin served over HTTP/3. */
class Http3Origin(
    val host: String,
) : HttpExchange,
    StreamLanes,
    DatagramLane

/** An origin served over HTTP/1. */
class Http1Origin(
    val host: String,
) : HttpExchange,
    StreamLanes

/** An origin served over MQTT. */
class MqttOrigin(
    val host: String,
) : StreamLanes,
    Redelivery

/** An origin served over Server-Sent Events. */
class SseOrigin(
    val host: String,
) : HttpExchange,
    Resumable
