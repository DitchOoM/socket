---
sidebar_position: 4
title: Linux (x64/arm64)
---

# Linux Native

On Linux, socket uses **io_uring** for TCP and UDP sockets, **epoll** for QUIC, and **OpenSSL** for TLS, providing zero-copy data transfer with Kotlin/Native.

## Supported Targets

- Linux x64 (linuxX64)
- Linux ARM64 (linuxArm64)

## Requirements

### Kernel Version

**TCP and UDP sockets need Linux kernel 5.13 or newer** (June 2021), or 5.10.162 or newer of the 5.10 long-term line, which carries the io_uring of 5.15. They are the first whose io_uring has a poll that stays armed, which wakes the library's loop. This covers the standard kernels of:
- Ubuntu 22.04+ (20.04 with its HWE kernel, 5.15)
- Debian 12+, and Debian 11 with its current 5.10 kernel (5.10.162 or newer; `uname -v` shows the exact version)
- Fedora 34+ with updates
- RHEL 9+ (io_uring is switched off there by default, see `kernel.io_uring_disabled` below)

A 5.10 kernel before 5.10.162, Ubuntu 20.04's first kernel (5.4) and RHEL 8 (4.18) are too old. On such a kernel the first TCP or UDP operation fails with `IoUringUnavailableException`; `errno` is `ENOSYS` (38) when the kernel has an io_uring that is too old. QUIC does not use io_uring.

Check your kernel version:
```bash
uname -r
```

### TCP and UDP sockets need io_uring

Native Linux TCP connections and listeners and `UdpSocket` run only on io_uring; they have no epoll fallback. QUIC (and HTTP/3 and WebTransport over it) has its own epoll loop and needs no io_uring, so it also runs where a container blocks io_uring. When the kernel gives the process no ring, the first operation fails with `IoUringUnavailableException` (TCP: `com.ditchoom.transport`; UDP: `com.ditchoom.udp`) carrying the kernel's `errno`. The usual causes:

- **A container seccomp profile that blocks io_uring.** Docker 25+ and Kubernetes `RuntimeDefault` do. Allow `io_uring_setup`, `io_uring_enter` and `io_uring_register` in the profile, or for a trusted workload run with `docker run --security-opt seccomp=unconfined`. In Kubernetes set `securityContext.seccompProfile.type: Unconfined`, or point `localhostProfile` at a profile that allows those three syscalls.
- **The `kernel.io_uring_disabled` sysctl** set to `1` or `2` (`sysctl kernel.io_uring_disabled`; `0` enables it).
- **A kernel older than 5.13** (or than 5.10.162 in the 5.10 line).

The JVM targets are unaffected.

### Runtime Dependencies

**None** - both OpenSSL and liburing are statically linked into the library. You only need a compatible kernel (see above).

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

### io_uring Async I/O

The Linux implementation uses io_uring, a modern async I/O interface that:

- Provides kernel-level async operations without syscall overhead per operation
- Supports batching multiple I/O operations
- Enables true zero-copy data transfer via `BufferFactory.deterministic()` buffers with native memory access

Key components:
- `IoUringManager` - manages the shared io_uring ring and completion dispatch
- `LinuxTcpConnection` - the connection, with io_uring-based connect/read/write
- `LinuxTcpListener` - the listener, with io_uring-based accept

### OpenSSL TLS

TLS is provided via statically-linked OpenSSL 3.0 LTS libraries that are bundled with the library.

**Why static linking?** Kotlin/Native's toolchain bundles glibc 2.19 (from 2014), but modern Linux distributions ship OpenSSL compiled against newer glibc (2.33+). By statically linking OpenSSL built on CentOS 7 (glibc 2.17), we ensure compatibility across all systems.

The static OpenSSL libraries:
- Are built reproducibly via Docker/Podman (see `buildSrc/openssl/`)
- Support OpenSSL 3.0.16 LTS (maintained until 2026)
- Minimal build (~9MB) with only modern TLS algorithms (no legacy ciphers)
- Supports TLS 1.2/1.3 with AES-GCM, ChaCha20, ECDHE, RSA, SHA-256/384

### CA Certificates

System CA certificates are loaded from standard locations:
- `/etc/ssl/certs/ca-certificates.crt` (Debian/Ubuntu)
- `/etc/pki/tls/certs/ca-bundle.crt` (RHEL/Fedora/CentOS)
- `/etc/ssl/ca-bundle.pem` (OpenSUSE)
- `/etc/ssl/cert.pem` (Alpine/Arch)

## Graceful Degradation

If io_uring is not available, the first TCP or UDP operation fails with `IoUringUnavailableException`, whose message says why. There is no fallback for these sockets yet. QUIC is not affected: it runs on epoll.

To check if your system supports io_uring:
```bash
# Should return 0 if io_uring is available
cat /proc/sys/kernel/io_uring_disabled 2>/dev/null || echo "io_uring available"
```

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

## Rebuilding OpenSSL (maintainers only)

If you need to update the bundled OpenSSL version:

```bash
# Update version in gradle/libs.versions.toml first, then:

# Build for current architecture
./buildSrc/openssl/build-openssl.sh

# Build for specific architecture
./buildSrc/openssl/build-openssl.sh x64
./buildSrc/openssl/build-openssl.sh arm64

# Build for both (requires ARM64 cross-compiler for arm64 on x64)
./buildSrc/openssl/build-openssl.sh all

# Verify the build
cat libs/openssl/linux-x64/VERSION
cat libs/openssl/linux-arm64/VERSION
```

Requirements:
```bash
# Basic build tools
sudo apt install build-essential perl wget

# For ARM64 cross-compilation on x64
sudo apt install gcc-aarch64-linux-gnu
```

The build process:
1. Downloads OpenSSL source with SHA256 verification
2. Configures with minimal TLS build (no legacy algorithms)
3. Builds static libraries with `-fPIC`
4. Outputs to `libs/openssl/linux-{x64,arm64}/`

Anyone can rebuild and verify the checksums match.
