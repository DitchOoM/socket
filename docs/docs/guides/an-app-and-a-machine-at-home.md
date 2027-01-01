---
title: An app that talks to a machine at home
---

# An app that talks to a machine at home

A phone app and a server in the same house: the server has a certificate of its own (no authority signed it), the app learns which server to trust from
a QR code, and the app must work on a network that keeps UDP back. Five things are needed, and each is a few lines.

## 1. The certificate: pin its key, from the QR code

A QR code (or a link the server prints) carries the server's address and a **key pin**: `sha256/` and the base64 of the SHA-256 of the certificate's public key.
The pin is of the key, so a renewed certificate of the same key pairs again with no new code. The server's side prints it from its certificate:

```sh
openssl x509 -in server.pem -pubkey -noout | openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary | openssl base64
```

Or in code, from the certificate's PEM or DER (`KeyPin.ofCertificate`), where the [QUIC page](../quic/connection.md#server-certificate-trust) says what is hashed. The app
reads the text with `KeyPin.parse`; a text that is no pin says what it looked like and what is wanted (`NotAKeyPin.Text`), so a bare base64 without `sha256/` is told so.

## 2. One check for every HTTP version, and HTTP/3 first

`HttpSettings.withTls` holds for HTTP/1.1, HTTP/2 and HTTP/3 alike, and `withHttp3` tries QUIC first and falls back to TCP by itself (HTTP/2, or HTTP/1.1 if the
server has only that). A network that blocks UDP costs the first 250 ms once, then the origin is remembered as TCP-only for a minute.

```kotlin given="owner: ConnectionScope, fromTheQrCode: String, host: String"
import com.ditchoom.http.api.HttpResult
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.quic.withHttp3
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.KeyPin
import com.ditchoom.transport.tls.KeyPins

val pin = KeyPin.parse(fromTheQrCode).orReturn { return Outcome.failed(it) } // "sha256/..."
val settings =
    HttpSettings.Default
        .withTls(TlsConfig.Default.withCertificateCheck(CertificateCheck.PinnedKey.of(KeyPins.of(pin)))) // no root, no name, no date: the key alone
        .withHttp3(Quiche)
val http = owner.httpClient(settings)
when (val answer = http.get("https://$host:8443/ping", Bodies.Text)) {
    is HttpResult.Success -> println(answer.value)
    is HttpResult.NotSent -> println(answer.why) // NeitherConnected names the HTTP/3 and the TCP failure
    else -> println(answer)
}
```

A second pin (`KeyPins.of(now, next)`) lets the server change its key without a new QR code.

## 3. The server: the same port number for both

A machine at home binds `bindHttp` (HTTP/1.1 and HTTP/2, TCP) and `bindHttp3` (HTTP/3, UDP) at one port number, with one identity and one handler, and launches
both `serve` calls: see [who launches `serve` and who ends it](../http/server.md#a-bind-without-a-block-who-runs-serve-who-ends-it).

## 4. Android 17: the permission for the local network

From Android 17 (API 37) an app that targets API 37 or higher reaches the local network only while it holds the runtime permission
`ACCESS_LOCAL_NETWORK`. Without it the system drops the app's local traffic: a connect times out, a UDP send fails with `EPERM`. The library reads the state and
names the permission, so the app needs no string of its own (`AndroidLocalNetworkAccess`, in the artifact `network-monitor`, which the library brings):

```kotlin skip="Android only: the code of an Activity"
// AndroidManifest.xml:  <uses-permission android:name="android.permission.ACCESS_LOCAL_NETWORK" />
when (NetworkMonitor.androidLocalNetworkAccess()) {
    AndroidLocalNetworkAccess.Allowed -> connect()
    AndroidLocalNetworkAccess.Denied -> requestPermissions(arrayOf(AndroidLocalNetworkAccess.PERMISSION), REQUEST_CODE) // then connect() in the result
    AndroidLocalNetworkAccess.Unknown -> connect() // no application context yet: androidx.startup installs it at process start, so this is a test
}
```

A connect that the system dropped is a `NeedsUser(AllowLocalNetwork)` failure on Apple (which says so at once), and on Android a connect that the permission
holds back ends as the QUIC refusal that names `AndroidLocalNetworkAccess.PERMISSION` (`QuicRefusal.Platform`, "declare ... in the manifest and request it at runtime").

## 5. iOS: the usage text

The first connection to an address of the local network shows the system's prompt, with the text the app gives in its `Info.plist` under
`NSLocalNetworkUsageDescription`. The key is required, and the text is the whole of what the person is told, so say what the app sends and to whom:

```xml
<key>NSLocalNetworkUsageDescription</key>
<string>The app talks to the server in your home to send your photos.</string>
```

`NSBonjourServices` is needed only to browse for services by Bonjour name; a connect to an address from a QR code does not use it. A user who said no makes the
connect end with `Connect.AccessDenied` naming `NetworkAccess.LocalNetwork`, and its `kind` is `NeedsUser(AllowLocalNetwork)`: show the setting
([error handling](../core-concepts/error-handling.md) has the `when`).
