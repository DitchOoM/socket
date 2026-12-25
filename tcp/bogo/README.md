# BoGo against our TLS over TCP

BoringSSL's BoGo runner (`ssl/test/runner`, Go) drives a shim through thousands of altered handshakes and records. Here the shim is
ours: it speaks the runner's flags and runs the test on the PUBLIC connection types (`TcpConnection.connect`, a TLS `TcpListener`),
so what is held is our code around the TLS library (record layer, handshake loop, close_notify, tickets, ALPN, typed failures), not
the library's crypto.

- `build-runner.sh <dir>`: fetches BoringSSL at the pinned commit (the one the stack ships), builds the runner and `launcher/`.
  The runner is changed in one line (`runner-test-name.patch`): it passes `-bogo-test-name`.
- `launcher/main.go`: the program the runner starts per test; it hands the flags to the Kotlin shim in the test JVM (or native
  image) over a loopback port, so the JVM starts once.
- `src/commonTest/.../bogo`: the shim (`BogoShim`), the flag table (`BogoFlags`, any other flag answers exit 89), the daemon, the
  ledger (`BogoLedger`). `BogoJvmTest` and `BogoLinuxTest` start the runner and compare.
- `ledger-jvm.txt`, `ledger-linux.txt`: one answer for every test. Format in `BogoLedger.kt`.

- `.github/workflows/bogo.yaml` runs both on a change of the TLS code and nightly; `ledger.diff` of its artifact is what moved.

An answer other than PASS says whose it is: `LIBRARY` (the TLS library's rule, and what it does), `NA` (the test asks for what our API
does not offer), `SKIP` (no option of ours honours the flag), `FAULT` (ours, to be cured). There is no kind for an outcome that varies:
such a test names a race, in the shim or in us, and that is what gets cured. The `engine` line names the library the ledger was drawn
on; the JDK changes some of its answers between updates, so a run on another one says so before it lists what differs.

The JVM and Linux native answer the same tests with `NA` and `SKIP`; the `LIBRARY` rows are where they differ. JSSE goes on with
messages BoringSSL refuses, names another alert, or leaves out something optional; what a peer can see is that it does not read an empty
TLS 1.3 record (the connection ends with bad_record_mac), sends no no_renegotiation, and does not resume TLS 1.2 by a ticket with a
lifetime hint of 0. Apple and Node have no ledger; the common tests `TlsPeerRulesTests` and `TlsServerWireRowsTests` hold the rules there.

Run: `tcp/bogo/build-runner.sh /tmp/bogo`, then `./gradlew :tcp:bogoJvmTest -Pbogo.runner=/tmp/bogo` or
`./gradlew :tcp:linuxX64Test --tests '*BogoLinuxTest*' -Pbogo.runner=/tmp/bogo`. A run writes `ledger-proposal.txt` beside its log:
a new failure is `UNTRIAGED` there until somebody says whose it is. `-Pbogo.only='Name;Other-*'` runs a few tests (the ledger is
then not held), `-Pbogo.jvmArgs=-Djavax.net.debug=ssl:handshake` adds JVM flags.
