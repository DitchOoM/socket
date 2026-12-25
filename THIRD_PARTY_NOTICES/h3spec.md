# h3spec

- Upstream: https://github.com/kazu-yamamoto/h3spec
- Licence: BSD-3-Clause
- What we took: the text of h3spec's test cases (0.1.15), the case list, and the malformations its QUIC transport and TLS cases name. The case names are h3spec's; the code that forges each malformed packet, plays it into a quiche connection and reads the verdict is ours (the packet injector under `quic-quiche/src/coreTest/.../core/inject`, written against RFC 9000 and RFC 9001)
- Our changes: the material is re-encoded as Kotlin source (or listed by name) for our tests; it is not the upstream file. Where a file is generated, the generator is under `scripts/conformance/`.
- Files carrying this notice:
  - `quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/quiche/core/conformance/H3SpecCases.kt`
  - `quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/quiche/core/conformance/H3SpecLedger.kt`
  - `quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/quiche/core/conformance/H3SpecPortedRows.kt`
  - `quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/quiche/core/conformance/H3SpecPortedRowRunner.kt`
  - `quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/quiche/core/conformance/H3SpecStateTests.kt`
  - `quic-quiche/src/coreTest/kotlin/com/ditchoom/quic/quiche/core/conformance/H3SpecTransportRows.kt`
  - `http3/h3spec/cases.txt`

## Upstream licence text

    Copyright (c) 2020, IIJ Innovation Institute Inc.
    All rights reserved.
    
    Redistribution and use in source and binary forms, with or without
    modification, are permitted provided that the following conditions
    are met:
    
      * Redistributions of source code must retain the above copyright
        notice, this list of conditions and the following disclaimer.
      * Redistributions in binary form must reproduce the above copyright
        notice, this list of conditions and the following disclaimer in
        the documentation and/or other materials provided with the
        distribution.
      * Neither the name of the copyright holders nor the names of its
        contributors may be used to endorse or promote products derived
        from this software without specific prior written permission.
    
    THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
    "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
    LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS
    FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE
    COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT,
    INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING,
    BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
    LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
    CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT
    LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN
    ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
    POSSIBILITY OF SUCH DAMAGE.
