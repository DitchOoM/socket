# quiche (Cloudflare)

- Upstream: https://github.com/cloudflare/quiche
- Licence: BSD-2-Clause (Copyright (C) 2018-2019, Cloudflare, Inc.). Full text: `quic-quiche/libs/quiche/include/quiche.h` keeps the upstream licence header at the top of the file.
- What we took: the C header (`quiche.h`, hand-curated: the caller-clock declarations are ours) that the JNI shim and the cinterops compile against. The native library itself is built from upstream source plus the patches in `quic-quiche/build.gradle.kts`; a binary that contains quiche must reproduce the notice below in its documentation.
- Files covered:
  - `quic-quiche/libs/quiche/include/quiche.h`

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
