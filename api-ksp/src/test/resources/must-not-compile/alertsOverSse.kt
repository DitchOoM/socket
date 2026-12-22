package case

import com.ditchoom.api.proto.MqttOrigin
import com.ditchoom.api.proto.SseOrigin
import com.ditchoom.api.proto.sample.AlertApi
import com.ditchoom.api.proto.sample.over

// An alert is redelivered until the peer takes it, and an SSE origin does not redeliver.
fun alertsOverSse(): AlertApi = AlertApi.over(SseOrigin("h")) // BREAK
// FIX: fun alertsOverSse(): AlertApi = AlertApi.over(MqttOrigin("h"))