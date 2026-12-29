---
title: Choosing the network
---

# Choosing the network

A device can be on Wi-Fi, on mobile and on a cable at once, and the system picks one. A config can say which networks its
connections may use:

```kotlin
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
- **A dial with no allowed network fails at once** with `Connect.NoAllowedNetwork`, and says why. It does not wait for a network. One case is
  different: on Android and Apple, QUIC that may use mobile and not the network the system picked asks the system for mobile, for as long as
  the connect timeout.
- **It is above `StandbyLink`.** `KeepReady` with a choice that leaves out mobile keeps nothing ready.
- **This host is always allowed.** A dial to a loopback address or to `localhost` uses no network.
- **A VPN counts as the networks that carry it**, where the system says which: a VPN over Wi-Fi is Wi-Fi. Android says so. Apple does not:
  while a VPN is the system's network there, a choice by kind refuses with `NetworkRefusal.KindUntold`.
- **A name can be looked up over another network.** The system resolves names its own way and takes no choice. An observer is told with
  `LookedUpOffChoice`. Dial an address when the name must not leave over another network.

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
| a QUIC connection in the VPN that gets no answer | stays in the VPN | may go on over mobile, with the migration policy and `StandbyLink` you set |
| a QUIC connection on mobile when the VPN comes up | sends nothing there any more: it goes on in the VPN where it may move, else it waits, and goes on when the VPN is gone. The idle timeout ends it | goes on over mobile |

- **It is for one config**: give the config to one dial, and only that connection has it; give it to a client, and all its connections have it.
- **On Apple it needs mobile or Wi-Fi by kind**: a choice that the VPN itself fulfils cannot be told apart there (`KindUntold`).
- **A VPN that carries only some addresses is not always seen.** While the system's default network is no VPN, there is none to go around for this library.
- **Multicast on an interface you name, and `UdpSocket.connect(requiredInterface = …)`,** take `AroundVpn.Allowed` as an argument: they may leave beside a VPN, and nothing
  there can check.

## Where it can be chosen

What cannot be chosen is refused with `NetworkRefusal.CannotChoose`, never ignored.

| | Android, Apple | JVM on a desktop or server, Linux, Windows, Node | Browser |
|---|---|---|---|
| QUIC, HTTP/3, WebTransport | by kind, or by an address where the system tells them; not by name (`NameUntold`) | refused | refused |
| TCP, HTTP/1.1, HTTP/2, UDP | refused | refused | |
| `bindTcp`, `bindUdp`, `bindQuic` | refused: `Listen.ChoosesNoNetwork` | refused | |

A QUIC connection that was opened on a network beside the one the system picked stays on it: it does not move, and tells its server so.
