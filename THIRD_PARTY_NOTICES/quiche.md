# quiche (Cloudflare)

- Upstream: https://github.com/cloudflare/quiche
- Licence: BSD-2-Clause (Copyright (C) 2018-2019, Cloudflare, Inc.). Full text: `quic-quiche/libs/quiche/include/quiche.h` keeps the upstream licence header at the top of the file.
- What we took: the C header (`quiche.h`, hand-curated: the caller-clock declarations are ours) that the JNI shim and the cinterops compile against. The native library itself is built from upstream source plus the patches in `quic-quiche/build.gradle.kts`; a binary that contains quiche must reproduce the notice below in its documentation. `octets` (the quiche workspace crate, also BSD-2-Clause, Copyright (C) Cloudflare, Inc.) is linked into the same library and is covered by the same text.
- Binaries that contain quiche, and so carry this file under `META-INF/third-party/<artifact id>/` (jar, aar; the artifact id is `quic-quiche`, or `quic-quiche-natives-<host>` for a natives jar) or as the klib notice holder: `quic-quiche-natives-<host>` (libquiche), the `quic-quiche` aar (`libquiche.so`) and klibs (`libquiche.a`), `quic-quiche-natives-all`. The other native code inside those binaries has its own notice: `boringssl.md`, `quiche-rust-crates.md`.
- Test certificates (subject CN=quic.tech): `cert.crt` and `cert.key` in `.ci/consumer-smoke/testcerts/`, `http3/src/jvmTest/resources/certs/`, `quic-quiche/testcerts/`, `quic-quiche/src/jvmTest/resources/certs/`, `quic-quiche/src/androidInstrumentedTest/resources/certs/` and `testsuite/src/jvmTest/resources/certs/` are byte-identical to `quiche/examples/cert.crt` and `cert.key` of the quiche repository (checked by md5: crt a6855f96..., key 8103fd0b...). The three `two-cert-chain.crt` beside the quic-quiche ones have the same subject and are not in upstream's examples folder; whether they are built from the upstream certificate is unknown. They are test inputs, not part of any published artifact. Upstream puts the repository `COPYING` (the text below) over them. The `CN=localhost` sets (`http3/testcerts`, `http3/src/androidInstrumentedTest`, `webtransport*/testcerts`) are not upstream's.
- Files covered:
  - `quic-quiche/libs/quiche/include/quiche.h`
  - the quiche example certificates named above (data, listed here because a PEM cannot carry a comment)

## Upstream licence text

    Copyright (C) 2018-2019, Cloudflare, Inc.
    All rights reserved.
    
    Redistribution and use in source and binary forms, with or without
    modification, are permitted provided that the following conditions are met:
    
        * Redistributions of source code must retain the above copyright
          notice, this list of conditions and the following disclaimer.
    
        * Redistributions in binary form must reproduce the above copyright
          notice, this list of conditions and the following disclaimer in the
          documentation and/or other materials provided with the distribution.
    
    THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
    ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
    WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
    DISCLAIMED. IN NO EVENT SHALL <COPYRIGHT HOLDER> BE LIABLE FOR ANY
    DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
    (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
    LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
    ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
    (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
    SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
