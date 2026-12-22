# h2spec

- Upstream: https://github.com/summerwind/h2spec
- Licence: MIT
- What we took: the names and descriptions of h2spec's test cases and, for rows that replay a case, the frame bytes h2spec sends (v2.6.0)
- Our changes: the material is re-encoded as Kotlin source (or listed by name) for our tests; it is not the upstream file. Where a file is generated, the generator is under `scripts/conformance/`.
- Files carrying this notice:
  - `http2/src/commonTest/kotlin/com/ditchoom/http/h2/H2SpecVectors.kt`
  - `http2/src/commonTest/kotlin/com/ditchoom/http/h2/H2SpecRows.kt`
  - `http2/src/commonTest/kotlin/com/ditchoom/http/h2/ServerConformanceTest.kt`
  - `http2-testkit/fixtures/h2spec` (the 147 recordings of what h2spec v2.6.0 sent to our server and what it was answered; they ship in the http2-testkit jar, with this notice under `META-INF/third-party/http2-testkit/`)
  - `http2-testkit/src/commonMain/kotlin/com/ditchoom/http/h2/testkit/H2SpecFixtureData.kt` (the same recordings as Kotlin source)

## Upstream licence text

    The MIT License
    
    Copyright (c) 2014 Moto Ishizawa
    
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
