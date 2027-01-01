---
sidebar_position: 3
title: UDP relay
---

# UDP relay

A device behind a home router has no address that others can reach. With a UDP relay it borrows one: it holds an HTTP/3 connection to your
server, the server gives it a public address and port, and whatever arrives there comes down that connection, each datagram with its sender's
address. The device answers the same way. A QUIC server runs over it unchanged, and whoever dials it needs nothing but a QUIC client.

This is CONNECT-UDP with `Connect-UDP-Bind`, as [draft-ietf-masque-connect-udp-listen-16](https://datatracker.ietf.org/doc/draft-ietf-masque-connect-udp-listen/16/)
describes it. The draft is no RFC yet, so all of it is experimental, and off by default.

## The device

```kotlin given="connection: com.ditchoom.http.h3.client.Http3Connection, identity: TlsIdentity, tellOthers: (SocketAddress) -> Unit"
import com.ditchoom.http.Authority
import com.ditchoom.http.h3.tunnel.UdpProxyTemplate
import com.ditchoom.http.h3.tunnel.UdpRelayRequest

val proxy = UdpProxyTemplate.wellKnown(Authority("relay.example.com"))
connection.openUdpRelay(UdpRelayRequest(proxy)) { // this: UdpRelayChannel, a bound UDP channel
    val relay = this
    tellOthers(localAddress) // 203.0.113.9:40007, at the server
    awaitRoomFor(1_200.bytes) // QUIC's first packets need that much
    connectionScope {
        val listener = bindQuic(Quiche, relay, Alpn("chat"), QuicTlsConfig.of(identity)).orReturn { return@connectionScope }
        listener.serve { println("somebody dialled: $this") }
    }
}.fold({ }, { println("no address: $it") })
```

The connection needs QUIC datagrams: `QuicClientOptions.withDatagrams(DatagramSupport.Enabled())`.

## The server

```kotlin given="publicIp: IpAddress.V4, isOurUser: (com.ditchoom.sansio.Fields) -> Boolean"
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.H3ServerSettings
import com.ditchoom.http.h3.server.withHttp3
import com.ditchoom.http.h3.tunnel.UdpProxyUse
import com.ditchoom.http.h3.tunnel.UdpRelayAddress
import com.ditchoom.http.h3.tunnel.UdpRelayPorts
import com.ditchoom.http.h3.tunnel.UdpRelayUse
import com.ditchoom.http.h3.tunnel.UdpTunnelAdmit
import com.ditchoom.http.server.HttpServerOptions

val relays =
    UdpRelayUse.On(UdpRelayAddress.V4(publicIp), UdpRelayPorts(Port(40_000), Port(49_999))) { ask ->
        if (isOurUser(ask.fields)) UdpTunnelAdmit.Allow else UdpTunnelAdmit.Refuse(Status(407))
    }
val noTunnels = UdpProxyUse.On { UdpTunnelAdmit.Refuse(Status(403)) }
val options = HttpServerOptions.Default.withHttp3(H3ServerSettings.Default.withUdpProxy(noTunnels.withRelay(relays)))
```

This server gives addresses and opens no tunnels. A relay has an admission of its own: a server that lets its users open tunnels has not said that they may have an address. The ports have to be
open in the firewall. Every relay counts as one tunnel in `UdpTunnelLimits`.

**How fast.** One relay has a rate of its own: 5,000 datagrams and 20 Mbit a second, each way by itself. `UdpRelayLimits.withRate` sets another:

```kotlin given="relays: com.ditchoom.http.h3.tunnel.UdpRelayUse.On"
import com.ditchoom.http.h3.tunnel.UdpRelayLimits
import com.ditchoom.http.h3.tunnel.UdpTunnelRate

val faster = relays.withLimits(UdpRelayLimits.Default.withRate(UdpTunnelRate.PerSecond.of(12_000, 6_250_000.bytes))) // 50 Mbit
```

What the client sends also counts in the rates of its connection, its client and the whole proxy, as a tunnel's datagrams do. What others send to
it counts against its connection and its client only, never against the proxy: a flood of strangers takes nothing from other clients. So the most that
can arrive at all relays together is the rate of one times how many there are, and there are never more than ports in the range or than `UdpTunnelLimits.proxy` has tunnels.

**Which network.** A relay's port is opened at this server as any `bindUdp`: over a network that its config's `withNetworks` allows, and around a VPN only with
`withAroundVpn`; where there is none, or the system cannot choose, the client gets no address (503). At
the device, all of a relay goes through its HTTP/3 connection, and so over the networks *that* connection's config allows, and around a VPN only where it does. The
QUIC server or client that runs over the relay has no network of its own to choose: give it a config without `withNetworks`.

## What the server does not let happen

A tunnel has one target, which the server checks once. A relay has none: the client writes an address in front of every datagram. So the
server sends only to an address **that wrote to this very port first**, and an app cannot switch that off.

- An address that wrote is checked like a tunnel's target before anything of it is passed on. This host, private networks, link-local,
  multicast and cloud-internal addresses are refused although they wrote first, and so is the relay's own address. `withTargets` allows others.
- Until it has written again after something was sent to it, it gets at most three times the octets that came from it, headers counted: the
  rule QUIC has for an address nobody has proven. Afterwards it gets at most 1 MiB for each time it writes.
- It is forgotten after two minutes without a word of its own, however much is sent to it, and at once when the relay ends.
- At most 64 senders are remembered, and at most 50 new ones a second are looked at. When the memory is full, a new one takes the place of one
  that never wrote again, or else of the one that is silent longest. **A QUIC caller keeps its place** as soon as it uses the connection id your
  device gave it, for that shows that it received something; it loses it only by two minutes of silence.
- Nobody is heard who writes from the ports of DNS, NTP, SSDP, mDNS and memcached: such services answer a forged question with a flood. (Not
  with `withTargets(Checked)`, which judges alone.)
- A port that was given back rests for as long as a silent sender is remembered, unless every other one that is tried is taken.
- What is for anybody else is dropped without a word, and counted.

`UdpRelayLimits` sets the memory, the pace of new senders, the silence, the idle time and the rate; no limit of these can be switched off but the idle one and the rate.

## What somebody with a valid login can still do

| What | What holds it back | What you can do |
|---|---|---|
| Send to anybody who wrote to the port, for as long as they write | That is the feature | Admit only users you know |
| Hide a server of their own behind your address | The rate of a relay (20 Mbit) and the number of tunnels of a client; an hour without a datagram ends it | Answer reports of abuse: the facts `UdpRelayOpened` and `UdpRelaySender` say who had which port and who wrote to it |
| Aim the relay at a victim by forging the victim's address: needs a network that lets forged packets out | Two forged packets are enough: the client knows what it sends, so nothing in a packet proves an address against it. But every datagram that goes to the victim the client has sent itself, so it gains no strength, only your address in place of its own; many empty ones weigh more there than on the way here, by their headers. One more forged packet buys 1 MiB, within the client's rate | Lower `withRate`; watch `overAllowance` and `sendersRefused` of `UdpRelayClosed` |
| Probe which addresses exist | Nothing goes out to one that did not write; the drop is not told | Watch `toStrangers` |
| Reach the server's own network | The addresses are refused, also when they wrote first | Refuse other public addresses that trust this server in `withDialCheck` |
| Use up the ports | The limits of tunnels: per connection, per client address, for the whole server | Give the range at least as many ports as `UdpTunnelLimits.proxy` has tunnels |

And without any login:

| What | What holds it back |
|---|---|
| Write to a relay's port: it is public | The client's queue is bounded, the rates hold for what comes in too, and the protocol above has to know its own (QUIC does) |
| Keep new callers out by a flood from many forged addresses | A QUIC caller that got one answer keeps its place, and no forged address can hold one for long. But a new caller's first packet is one of the 50 a second that are looked at: a flood of 5,000 a second (2 Mbit/s) leaves it a chance of one in a hundred, for as long as it lasts |
| Hold places from real addresses of its own | Each needs an answer of your device and a word every two minutes. Your device sees them, and `UdpRelaySender` names them |
| Use up the rates by writing much to a port | One relay's own rate, and only for what comes in: past it that relay's callers lose datagrams too, for as long as the flood lasts. Two flooded relays of one connection use up the connection's datagrams. No other client's rate is touched |
| Read what passes | QUIC inside is encrypted end to end. The server sees addresses, sizes and times |
| Reach the next user of a port with late packets | A port rests before it is given again; ports are drawn at random; a sender is known to one relay only |

The server cannot see whether a sender's address is forged. Nothing here proves an address: a QUIC server behind the relay does that with its own handshake.
