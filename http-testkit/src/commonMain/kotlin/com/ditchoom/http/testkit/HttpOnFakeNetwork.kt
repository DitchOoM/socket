@file:OptIn(InternalSocketApi::class)

package com.ditchoom.http.testkit

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.client.HttpClient
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.httpClientOn
import com.ditchoom.tcp.Reach
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi

/**
 * The app's HTTP client on this network: `httpClient` of [owner], its connections this network's and its waits in the test's virtual time.
 * Make [owner] with `net.config()`. In a replayed app the network is the replay's (`AppReplay.net`). TLS is accepted and not simulated, so no
 * version is picked: calls are HTTP/1.1 unless the settings or the request name HTTP/2.
 */
@ExperimentalHttpApi
fun FakeNetwork.httpClient(
    owner: ConnectionScope,
    settings: HttpSettings = HttpSettings.Default,
): HttpClient = owner.httpClientOn(settings, Reach.Through(this))
