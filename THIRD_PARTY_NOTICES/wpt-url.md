# web-platform-tests (url/resources)

- Upstream: https://github.com/web-platform-tests/wpt
- Licence: BSD-3-Clause
- What we took: the test data of `url/resources` (`urltestdata.json`, `toascii.json`, `percent-encoding.json`, and the case counts of `setters_tests.json`), pinned at commit 078ddfbdf50e1444e3de9f3f47de93bee84e28c0; the sha256 of each file is in the header of the generated file
- Our changes: the data is re-encoded as Kotlin source for our tests; it is not the upstream file. The generator is `scripts/conformance/wpt_url_vectors.py`. The verdicts of the rows are ours.
- Files carrying this notice:
  - `http-core/src/commonTest/kotlin/com/ditchoom/http/WptUrlVectors.kt`
  - `http-core/src/commonTest/kotlin/com/ditchoom/http/WptUrlTables.kt`
  - `http-core/src/commonTest/kotlin/com/ditchoom/http/WptUrlLedgerTest.kt`
  - `http-core/src/commonTest/kotlin/com/ditchoom/http/WptUrlDeviations.kt`
  - `http/src/commonTest/kotlin/com/ditchoom/http/client/WptPercentEncodingVectors.kt`
  - `http/src/commonTest/kotlin/com/ditchoom/http/client/WptPercentEncodingTest.kt`

## Upstream licence text

    The 3-Clause BSD License
    
    Copyright © web-platform-tests contributors
    
    Redistribution and use in source and binary forms, with or without modification, are permitted
    provided that the following conditions are met:
    
    1. Redistributions of source code must retain the above copyright notice, this list of conditions
    and the following disclaimer.
    
    2. Redistributions in binary form must reproduce the above copyright notice, this list of conditions
    and the following disclaimer in the documentation and/or other materials provided with the
    distribution.
    
    3. Neither the name of the copyright holder nor the names of its contributors may be used to endorse
    or promote products derived from this software without specific prior written permission.
    
    THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS OR
    IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND
    FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR
    CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
    DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
    DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER
    IN CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF
    THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
