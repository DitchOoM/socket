# IETF RFC code components (ABNF, tables, test vectors)

- Upstream: the RFCs published by the IETF (https://www.rfc-editor.org/): RFC 9112 and RFC 9110 (ABNF grammar), RFC 9204 Appendix A (QPACK static table), and the worked examples and test vectors printed in RFC 7541, RFC 9204 and similar documents.
- Licence: code components of an RFC are licensed under the Revised (3-clause) BSD licence by the IETF Trust Legal Provisions (TLP) section 4 and BCP 78. Text outside code components is not licensed for modification and is not copied here.
- What we took: the ABNF productions of RFC 9112 and RFC 9110 (turned into grammar test rows by `scripts/conformance/rfc9112_grammar.py`), and the QPACK static table of RFC 9204 Appendix A (`scripts/conformance/qpack_static_table.py`).
- Our changes: re-encoded as Kotlin test data; rows are generated from the productions.
- Also copied by hand (vectors and tables, each file's header names the RFC and the appendix): RFC 7541 Appendix A (HPACK static table), Appendix B (Huffman code table), Appendix C (worked examples); RFC 9204 Appendix A (QPACK static table) and Appendix B (examples); RFC 9000 Appendix A.1 (variable-length integers). No RFC 9001 / RFC 8448 (TLS, QUIC key) vectors are copied in this repository.
- Three of those are compiled into published artifacts, not only tests: the HPACK static table (`Hpack.kt`), the Huffman table (`FieldCompression.kt`) and the QPACK static table (`QpackStaticTable.kt`). So the `http-core`, `http2` and `http3` artifacts carry this file: `META-INF/third-party/<artifact id>/ietf-rfc.md` (for example `META-INF/third-party/http2/ietf-rfc.md`) in the jar and the aar, and `ThirdPartyNotices.TEXTS` under the same path in the klibs.
- Files carrying this notice:
  - `http1/src/commonTest/kotlin/com/ditchoom/http/h1/Rfc9112Vectors.kt`
  - `http3/src/commonTest/kotlin/com/ditchoom/http/h3/QpackRfcStaticTable.kt`
  - the files listed for `ietf-rfc.md` in `manifest.txt` (HPACK, QPACK and variable-length integer tests and tables)

## Licence text (IETF Trust Legal Provisions, section 4.e)

    Copyright (c) 2021 IETF Trust and the persons identified as the document authors. All rights reserved.
    (The year and authors are those of the RFC each component comes from.)

    Redistribution and use in source and binary forms, with or without modification, are permitted provided that the following conditions are met:

    - Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer.

    - Redistributions in binary form must reproduce the above copyright notice, this list of conditions and the following disclaimer in the documentation and/or other materials provided with the distribution.

    - Neither the name of Internet Society, IETF or IETF Trust, nor the names of specific contributors, may be used to endorse or promote products derived from this software without specific prior written permission.

    THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
