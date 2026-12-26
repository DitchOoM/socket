---
sidebar_position: 4
title: Linux (x64/arm64)
---

# Linux Native

On Linux, socket uses **epoll** for TCP (with and without TLS), UDP and QUIC, and a statically linked TLS library for TLS over TCP. Its sockets open no io_uring, so they work where a container or a sysctl blocks io_uring.

## Supported Targets

- Linux x64 (linuxX64)
- Linux ARM64 (linuxArm64)

## Requirements

### Kernel Version

TCP with and without TLS, `UdpSocket`, and QUIC (with HTTP/3 and WebTransport over it) need nothing special of the kernel, and nothing special of a container's seccomp profile.

### Runtime Dependencies

**None** - the TLS library and liburing are statically linked into the library.

### Build Dependencies (for development only)

```bash
# Debian/Ubuntu
sudo apt install liburing-dev

# Fedora/RHEL
sudo dnf install liburing-devel

# Arch Linux
sudo pacman -S liburing

# Alpine
apk add liburing-dev
```

## Implementation Details

### One to four epoll loops

TCP connections, listeners and `UdpSocket` share the process's loops, the same code as on the JVM and Android. A read or a write runs on the caller's thread while the socket can take it, and waits on a loop only when it cannot. A connection that waits holds no buffer.

### TLS over the same loops

The TLS library never sees the socket. It works over memory, one step at a time: what arrived goes in and plaintext comes out, a message goes in and records come out. The buffers on both sides come from the config's `bufferFactory`. One read opens every record at hand, and one send carries up to 64 KiB of records. A connection with TLS that waits holds no buffer either.

With a `bufferFactory` of your own that is not a pool, each connection keeps a small pool over it, so that a busy one reuses its buffers. One to two seconds after the last use that pool gives them back to your factory. A `BufferPool` you pass is used directly and never trimmed for you.

### BoringSSL

The TLS library is BoringSSL, linked statically into your binary. There is one copy of it: TLS over TCP and QUIC (quiche) use the same one.

- It comes as the Maven artifact `com.ditchoom.boringssl:boringssl-canonical`, which Gradle fetches with the library. Your machine and your users' need no TLS library of the system.
- It is the BoringSSL that quiche is built against, so an update of the one goes with an update of the other. This repository builds no TLS library of its own.
- TCP connections use TLS 1.2 and 1.3, QUIC uses TLS 1.3.

### CA Certificates

System CA certificates are loaded from standard locations:
- `/etc/ssl/certs/ca-certificates.crt` (Debian/Ubuntu)
- `/etc/pki/tls/certs/ca-bundle.crt` (RHEL/Fedora/CentOS)
- `/etc/ssl/ca-bundle.pem` (OpenSUSE)
- `/etc/ssl/cert.pem` (Alpine/Arch)

## Building

```bash
# Run x64 tests (on any Linux x64 machine)
./gradlew linuxX64Test

# Run ARM64 tests (requires ARM64 machine or cross-compilation headers)
./gradlew linuxArm64Test

# Build for release
./gradlew linuxX64MainKlibrary linuxArm64MainKlibrary
```

### Cross-compilation (x64 host building for ARM64)

To build/test ARM64 targets on an x64 machine, install cross-compilation tools:

```bash
# Ubuntu/Debian
sudo apt install gcc-aarch64-linux-gnu libc6-dev-arm64-cross

# Then you can build ARM64 targets
./gradlew linuxArm64MainKlibrary
```
