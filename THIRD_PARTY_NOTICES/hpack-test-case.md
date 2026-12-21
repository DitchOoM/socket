# hpack-test-case

- Upstream: https://github.com/http2jp/hpack-test-case
- Licence: MIT
- What we took: story files (HPACK header blocks written by several encoders, with the header lists they decode to), commit 8a1406e7d14bfcb6c046021f13cc15cfb162726d
- Our changes: the material is re-encoded as Kotlin source (or listed by name) for our tests; it is not the upstream file. Where a file is generated, the generator is under `scripts/conformance/`.
- Files carrying this notice:
  - `http2/src/commonTest/kotlin/com/ditchoom/http/h2/HpackVectors.kt`
  - `http2/src/jvmTest/resources/hpack-test-case/stories.zip`
  - `http2/src/jvmTest/resources/hpack-test-case/LICENSE`

## Upstream licence text

    Copyright (c) 2013 HTTP/2 Japan Community 
    
    Permission is hereby granted, free of charge, to any person obtaining
    a copy of this software and associated documentation files (the
    "Software"), to deal in the Software without restriction, including
    without limitation the rights to use, copy, modify, merge, publish,
    distribute, sublicense, and/or sell copies of the Software, and to
    permit persons to whom the Software is furnished to do so, subject to
    the following conditions:
    
    The above copyright notice and this permission notice shall be
    included in all copies or substantial portions of the Software.
    
    THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
    EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
    MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND
    NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE
    LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION
    OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION
    WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
