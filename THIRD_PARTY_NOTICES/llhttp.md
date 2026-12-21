# llhttp

- Upstream: https://github.com/nodejs/llhttp
- Licence: MIT
- What we took: the request and response test cases of llhttp's test suite (inputs and the log of what llhttp did), pinned at commit 063632a4857cc81e4501b1f00d7ab7a588c38031
- Our changes: the material is re-encoded as Kotlin source (or listed by name) for our tests; it is not the upstream file. Where a file is generated, the generator is under `scripts/conformance/`.
- Files carrying this notice:
  - `http1/src/commonTest/kotlin/com/ditchoom/http/h1/LlhttpVectors.kt`
  - `http1/src/commonTest/kotlin/com/ditchoom/http/h1/LlhttpTables.kt`

## Upstream licence text

    MIT License
    
    Copyright © 2018 Fedor Indutny
    
    Permission is hereby granted, free of charge, to any person obtaining a
    copy of this software and associated documentation files (the
    "Software"), to deal in the Software without restriction, including
    without limitation the rights to use, copy, modify, merge, publish,
    distribute, sublicense, and/or sell copies of the Software, and to permit
    persons to whom the Software is furnished to do so, subject to the
    following conditions:
    
    The above copyright notice and this permission notice shall be included
    in all copies or substantial portions of the Software.
    
    THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS
    OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
    MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN
    NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM,
    DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
    OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE
    USE OR OTHER DEALINGS IN THE SOFTWARE.
