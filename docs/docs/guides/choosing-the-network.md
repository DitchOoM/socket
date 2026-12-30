---
title: Choosing the network
---

# Choosing the network

A device can be on Wi-Fi, on mobile and on a cable at once, and the system picks one. A config can say which networks its
connections may use:

```kotlin
import com.ditchoom.transport.network.withNetworks

val config = TransportConfig.Default.withNetworks(AllowedNetworks.only(InterfaceKind.Wifi))
connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto"), config = config) { }.fold(
    { println("connected") },
    { why -> println(why) }, // Unreachable(TransportFailure.Connect.NoAllowedNetwork) when there is no Wi-Fi
)
```

| Choice | Meaning |
|---|---|
| `AllowedNetworks.All` | every network, as the system picks: the default |
| `AllowedNetworks.only(InterfaceKind.Wifi)` | Wi-Fi and nothing else |
| `AllowedNetworks.allBut(InterfaceKind.Cellular)` | anything but mobile |
| `AllowedNetworks.only(InterfaceName("en7"))`, `AllowedNetworks.only(InterfaceHolding(address))` | one interface, by its name or by an address it has |

- **The choice stands in the config**, so it is the same for TCP, UDP, QUIC, HTTP and WebTransport. A connection keeps the choice it was opened with:
  another choice is another config, and connections that are open do not change.
- **No byte goes over another network.** A QUIC connection that may use only Wi-Fi does not move to mobile when Wi-Fi goes, and does not ask for
  mobile. It waits; when Wi-Fi does not come back, the idle timeout ends it. An HTTP client sends no request over another network.
- **A TCP connection and a UDP channel cannot move, so they end when their network goes.** Reads answer
  `End.Lost` with `TransportFailure.Closed.NetworkLost`, which names the network and says why (`Gone`). A VPN that comes up ends nothing that runs (see "With a VPN"). Dial again: the new dial asks the choice anew.
- **A dial with no allowed network fails at once** with `Connect.NoAllowedNetwork`, and says why. It does not wait for a network. One case is
  different: where only mobile is allowed and the system picked another network, Android (and Apple, for QUIC) is asked for mobile, for as long as
  the connect timeout. A TCP connection or UDP channel holds it until it ends.
- **It is above `StandbyLink`.** `KeepReady` with a choice that leaves out mobile keeps nothing ready.
- **This host is always allowed.** A dial to a loopback address or to `localhost` uses no network.
- **A VPN counts as the networks that carry it**, where the system says which: a VPN over Wi-Fi is Wi-Fi. Android says so. Apple does not:
  while a VPN is the system's network there, a choice by kind refuses with `NetworkRefusal.KindUntold`.
- **A name can be looked up over another network.** On Android, TCP and UDP ask the chosen network's own DNS. Elsewhere, and for QUIC, the system resolves names its
  own way and takes no choice: an observer is told with `LookedUpOffChoice`. Dial an address when the name must not leave over another network.

## With a VPN

A connection whose network the system picks is in the VPN, as every app's is. A connection that is put on one network could go around it. **Nothing here does that
unless you say so**: TCP, UDP, HTTP, QUIC and WebTransport each have `AroundVpn.Never` as their own default.

```kotlin
val config =
    TransportConfig.Default
        .withNetworks(AllowedNetworks.only(InterfaceKind.Cellular))
        .withAroundVpn(AroundVpn.Allowed)
```

| While a VPN is the system's network | `AroundVpn.Never` | `AroundVpn.Allowed` |
|---|---|---|
| a dial that may use only a network beside the VPN | fails at once with `NetworkRefusal.BesideVpn` | goes over that network |
| a TCP connection or UDP channel beside it when the VPN comes up | finishes where it is: `Never` decides where a connection starts and may move, and a VPN ends none that runs. Only its network going ends it (`NetworkLost`, `Gone`) | goes on over its network |
| a QUIC connection in the VPN that gets no answer | stays in the VPN | may go on over mobile, with the migration policy and `StandbyLink` you set |
| a QUIC connection beside it when the VPN comes up | goes on where it is while that path answers, and moves into the VPN when a path there is better or its own answers no more | goes on over its network |
| an HTTP connection beside it when the VPN comes up | finishes the calls it carries and closes; every new call dials, and so follows the rule | is used on |

- **It is for one config**: give the config to one dial, and only that connection has it; give it to a client, and all its connections have it.
- **A path in the VPN is better** when its round trip is at least a quarter shorter than the present one and at least 10 ms shorter. The connection asks again after one second, then after twice as
  long each time, up to once a minute. Once in the VPN, it does not go back beside it. An app that wants its traffic in the VPN as soon as one works there says so:

  ```kotlin
  import com.ditchoom.transport.TransportConfig
  import com.ditchoom.transport.network.IntoVpn
  import com.ditchoom.transport.network.withIntoVpn

  val config = TransportConfig.Default.withIntoVpn(IntoVpn.OnceItAnswers)
  ```

- **An observer hears it once for each connection and VPN**: `RunsBesideVpn`, with the network the connection is on (`BesideVpn` of TCP, `LinkBesideVpn` of UDP, `QuicBesideVpn` of QUIC).
- **HTTP asks where the config chooses networks** (`withNetworks`). A client without a choice is not told of a VPN over HTTP/1.1 and HTTP/2: its idle connections stay in the pool.
- **On Apple it needs mobile or Wi-Fi by kind**: a choice that the VPN itself fulfils cannot be told apart there (`KindUntold`).
- **A VPN that carries only some addresses is not always seen.** While the system's default network is no VPN, there is none to go around for this library.
- **Multicast on an interface you name, and `UdpSocket.connect(requiredInterface = …)`,** take `AroundVpn.Allowed` as an argument: they may leave beside a VPN, and nothing
  there can check.

## Where it can be chosen

What cannot be chosen is refused with `NetworkRefusal.CannotChoose`, never ignored.

| | Android | Apple | Linux, JVM on Linux or macOS | JVM on Windows, Node | Browser |
|---|---|---|---|---|---|
| TCP, HTTP/1.1, HTTP/2, WebSocket | by kind or address | by kind or address | by name or address; by kind on native Linux | refused | |
| QUIC, HTTP/3, WebTransport | by kind or address | by kind or address | as TCP | refused | refused |
| `connectUdp` | by kind or address | by kind or address | as TCP | refused | |
| `bindUdp` | by kind or address | refused | as TCP | refused | |
| `bindTcp`, `bindQuic` (also over a channel), `bindUdpMulticast`, `openDatagramLink` | refused: `Listen.ChoosesNoNetwork` | the same | the same | the same | |

- **By name is not for phones:** Android and Apple do not tell the names of their networks (`NameUntold`).
- **A JVM on a desktop does not say what kind its networks are.** A choice by kind refuses (`KindUntold`), and the default network may be a VPN for all it knows: a
  network beside the default one needs `withAroundVpn(AroundVpn.Allowed)`.
- **A JVM needs our native library** (`tcp-natives-<host>`, `udp-natives-<host>`): without it a choice is refused.
- **Linux 5.7 or newer:** an older kernel lets only a privileged process put a socket on an interface, and the dial answers `NetworkRefusal.NotPermitted`.
- **A UDP channel put on a network reaches no peer on this host** by its loopback address.

`withNetworks` is in `com.ditchoom.transport.network`, in the module that knows the device's networks.

A QUIC connection that was opened on a network beside the one the system picked stays on it: it does not move, and tells its server so.
