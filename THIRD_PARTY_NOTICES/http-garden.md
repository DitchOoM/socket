# HTTP Garden

- Upstream: https://github.com/narfindustries/http-garden
- Licence: GPL-3.0 (https://github.com/narfindustries/http-garden/blob/main/LICENSE). Its code, payloads and prose are NOT in this repository.
- What we took: the group and number of each numbered entry of its `TROPHIES.md` (48 server, 24 transducer, 5 bonus and 2 bonus-bonus entries), pinned at commit b417e806c1b15e8ea0b9312f81a91fbdcbc7a83e, so that a ledger can say where each finding is held. The entries' titles, payloads, risk notes and timelines are not copied.
- Our changes: every row of ours is written by us from the behaviour an entry describes and the rules of RFC 9110 and RFC 9112; a row is not a copy of a payload. The ids are re-encoded as Kotlin source by `scripts/conformance/garden_trophies.py`.
- Files carrying this notice:
  - `http1/src/commonTest/kotlin/com/ditchoom/http/h1/GardenTrophies.kt`
  - `http1/src/commonTest/kotlin/com/ditchoom/http/h1/GardenTables.kt`
  - `http1/src/commonTest/kotlin/com/ditchoom/http/h1/GardenLedgerTest.kt`
  - `http1/src/commonTest/kotlin/com/ditchoom/http/h1/GardenDeviations.kt`
