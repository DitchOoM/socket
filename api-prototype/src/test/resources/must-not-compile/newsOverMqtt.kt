package case

import com.ditchoom.api.proto.MqttOrigin
import com.ditchoom.api.proto.SseOrigin
import com.ditchoom.api.proto.sample.NewsApi
import com.ditchoom.api.proto.sample.over

// A news lane is resumed after the origin ends it, and an MQTT origin does not resume.
fun newsOverMqtt(): NewsApi = NewsApi.over(MqttOrigin("h")) // BREAK
// FIX: fun newsOverMqtt(): NewsApi = NewsApi.over(SseOrigin("h"))