#!/usr/bin/env python3
"""Bulk download under delay/loss: our QUIC clients vs quic-go's client, against quic-go's and quiche's servers.

Runs on a Linux host with Docker. Two containers on a throw-away user-defined network (created here, removed on exit)
carry `tc netem` on their own eth0 only; no host interface, network, container or firewall rule is touched. Each run is
one client downloading one file from one server over the hq-interop protocol (the interop endpoints' contract), timed
as the wall time of the client process; a 1 KB download per cell gives the process-start + handshake baseline, which is
subtracted for goodput. The server's qlog (the sender: cwnd, smoothed rtt, losses, PTOs) is summarised per run.

Everything host specific comes from the environment (nothing about the rig is committed):
  BD_WORK   directory mounted at /work (default $PWD); layout below
  BD_IMAGE  image with tc, ip, timeout and openssl (default ditchoom-gate-interop:local)
  BD_JDK    a JDK 21+ home mounted at /jdk (default $JAVA_HOME)
  /work/peers/{qgo-server,qgo-client}            quic-go interop endpoints (.github/scripts/build-quic-go-interop.sh)
  /work/quiche/target/release/quiche-{server,client}            quiche apps, patched tree (optional)
  /work/quiche-pristine/target/release/quiche-{server,client}   quiche apps, upstream tree (optional)
  /work/jar/quic-interop.jar   (:quic-quiche:quicInteropJar), /work/jar/diag-image.jar (optional: qlog from our JVM client)
  /work/kn/test.kexe           (:quic-quiche:linkDebugTestLinuxX64, optional)

  netem-bulk-grid.py run --out DIR [--rtt 20,100,300,600] [--loss 0,0.5,1,2] [--jitter-row] [--sizes 1k:2,10m:5]
                         [--servers qgo,quiche] [--clients jvm,qgo,kn] [--rate 100mbit] [--mtu 1400]
A client may name the jar it runs, `jvmd@old`: /work/jar/old/quic-interop.jar (no qlog diag overlay), so two builds are
interleaved rep by rep in one run. --mtu sets both containers' eth0 MTU (a datagram over it is refused by the sender's
kernel, as DF makes it), to show path MTU discovery settling below the interface ceiling.
  netem-bulk-grid.py table DIR/results.jsonl
Delay is split evenly over both directions (RTT = 2 x one-way); loss applies to each direction independently.
"""
import argparse, glob, json, os, random, shutil, statistics, subprocess, sys, time

WORK = os.environ.get("BD_WORK", os.getcwd())
IMAGE = os.environ.get("BD_IMAGE", "ditchoom-gate-interop:local")
JDK = os.environ.get("BD_JDK", os.environ.get("JAVA_HOME", ""))
NET, SRV, CLI = "bdgrid-net", "bdgrid-server", "bdgrid-client"
UID = f"{os.getuid()}:{os.getgid()}"
PORTS = {"qgo": 4433, "quiche": 4434, "quichep": 4435}
SIZES = {"1k": 1024, "10m": 10 * 1024 * 1024, "50m": 50 * 1024 * 1024}


def sh(cmd, **kw):
    return subprocess.run(cmd, capture_output=True, text=True, **kw)


def dx(container, *cmd, user=UID, env=None, detach=False, timeout=None):
    c = ["docker", "exec"] + (["-d"] if detach else []) + ["-u", user]
    for k, v in (env or {}).items():
        c += ["-e", f"{k}={v}"]
    return sh(c + [container] + list(cmd), timeout=timeout)


def setup(servers):
    made = []
    if sh(["docker", "network", "inspect", NET]).returncode != 0:
        subprocess.run(["docker", "network", "create", NET], check=True, capture_output=True)
        made.append("net")
    for name in (SRV, CLI):
        subprocess.run(["docker", "run", "-d", "--name", name, "--hostname", name, "--network", NET, "--cap-add", "NET_ADMIN",
                        "-v", f"{WORK}:/work", "-v", f"{JDK}:/jdk:ro", "--entrypoint", "sleep", IMAGE, "infinity"],
                       check=True, capture_output=True)
    os.makedirs(f"{WORK}/certs", exist_ok=True)
    os.makedirs(f"{WORK}/www", exist_ok=True)
    if not os.path.exists(f"{WORK}/certs/cert.pem"):
        subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                        "-keyout", f"{WORK}/certs/priv.key", "-out", f"{WORK}/certs/cert.pem", "-days", "2",
                        "-subj", "/CN=server", "-addext", f"subjectAltName=DNS:{SRV},DNS:server"], check=True, capture_output=True)
    for n, sz in SIZES.items():
        p = f"{WORK}/www/f{n}"
        if not os.path.exists(p) or os.path.getsize(p) != sz:
            with open(p, "wb") as f:
                f.write(os.urandom(sz))
    for s in servers:
        os.makedirs(f"{WORK}/qlog/{s}", exist_ok=True)
        os.makedirs(f"{WORK}/srvlogs", exist_ok=True)
        port = PORTS[s]
        if s == "qgo":
            dx(SRV, "sh", "-c", f"exec /work/peers/qgo-server > /work/srvlogs/{s}.log 2>&1", detach=True,
               env={"ROLE": "server", "TESTCASE": "transfer", "CERTS": "/work/certs", "WWW": "/work/www", "PORT": str(port),
                    "LOGS": "/work/srvlogs", "QLOGDIR": f"/work/qlog/{s}"})
        else:
            tree = "quiche" if s == "quichep" else "quiche-pristine"
            dx(SRV, "sh", "-c", f"exec /work/{tree}/target/release/quiche-server --listen 0.0.0.0:{port} --cert /work/certs/cert.pem "
               f"--key /work/certs/priv.key --root /work/www --http-version HTTP/0.9 --no-retry > /work/srvlogs/{s}.log 2>&1",
               detach=True, env={"QLOGDIR": f"/work/qlog/{s}", "RUST_LOG": "error"})
    time.sleep(3)
    return made


def teardown():
    sh(["docker", "rm", "-f", SRV, CLI])
    sh(["docker", "network", "rm", NET])


def netem(rtt, jitter, loss, rate, mtu=0):
    if mtu:
        for c in (SRV, CLI):
            out = dx(c, "ip", "link", "set", "dev", "eth0", "mtu", str(mtu), user="0")
            if out.returncode != 0:
                raise SystemExit(f"ip link mtu failed on {c}: {out.stderr}")
    one = rtt / 2
    bdp = 12.5e6 * (rtt / 1000.0) if rate else 0
    limit = max(1000, int(2 * bdp / 1400)) if rate else 100000
    for c, r in ((SRV, rate), (CLI, None)):
        spec = ["delay", f"{one:g}ms"] + ([f"{jitter / 2:g}ms"] if jitter else []) + ["loss", f"{loss}%", "limit", str(limit)]
        if r:
            spec += ["rate", r]
        out = dx(c, "tc", "qdisc", "replace", "dev", "eth0", "root", "netem", *spec, user="0")
        if out.returncode != 0:
            raise SystemExit(f"tc failed on {c}: {out.stderr}")


def client_cmd(client, server, size, rundir):
    client, _, build = client.partition("@")
    url = f"https://{SRV}:{PORTS[server]}/f{size}"
    dl = f"/work/runs/{rundir}/dl"
    env = {"TESTCASE": "transfer", "DOWNLOADS": dl, "LOGS": f"/work/runs/{rundir}", "REQUESTS": url}
    if client in ("jvm", "jvmd", "jvmm"):
        if client in ("jvmd", "jvmm"):
            env["INTEROP_FLOW"] = "default"  # library-default flow control, not the interop config's 64/16 MiB
        if client == "jvmm":
            env["INTEROP_UDP_PAYLOAD"] = os.environ.get("BD_UDP_PAYLOAD", "1452")  # advertise quic-go's max_udp_payload_size
        cp = f"/work/jar/{build}/quic-interop.jar" if build else "/work/jar/quic-interop.jar"
        if not build and os.path.exists(f"{WORK}/jar/diag-image.jar"):
            cp = "/work/jar/diag-image.jar:" + cp
            env["QUIC_QLOG_DIR"] = f"/work/runs/{rundir}"
        env["ROLE"] = "client"
        env["INTEROP_WARMUP"] = "0"
        return env, ["/jdk/bin/java", "--enable-native-access=ALL-UNNAMED", "--add-opens", "java.base/java.nio=ALL-UNNAMED",
                     "-cp", cp, "com.ditchoom.quic.quiche.QuicInteropEndpointKt"]
    if client == "kn":
        return env, ["/work/wt/test-harness/quic-interop/kn-client.sh", "/work/kn/test.kexe"]
    if client == "qgo":
        env["ROLE"] = "client"
        return env, ["/work/peers/qgo-client", url]
    if client in ("quichec", "quichecp"):
        tree = "quiche" if client == "quichecp" else "quiche-pristine"
        return env, [f"/work/{tree}/target/release/quiche-client", "--no-verify", "--http-version", "HTTP/0.9",
                     "--max-data", "100000000", "--max-stream-data", "50000000", "--dump-responses", dl, url]
    raise SystemExit(f"unknown client {client}")


def summarize_qlog(path):
    s = dict(lost=0, pto=0, max_cwnd=0, last_cwnd=0, min_rtt=None, last_srtt=None, ssthresh=None, metrics=0, events=0)
    try:
        for line in open(path, errors="replace"):
            line = line.strip().lstrip("\x1e")
            if not line:
                continue
            try:
                e = json.loads(line)
            except ValueError:
                continue
            name = e.get("name", "") if isinstance(e, dict) else ""
            d = e.get("data", {}) if isinstance(e, dict) else {}
            s["events"] += 1
            if name.endswith("packet_lost"):
                s["lost"] += 1
            elif name.endswith("metrics_updated"):
                s["metrics"] += 1
                cw = d.get("congestion_window", d.get("cwnd"))
                if cw is not None:
                    s["last_cwnd"] = cw
                    s["max_cwnd"] = max(s["max_cwnd"], cw)
                for k, f in (("smoothed_rtt", "last_srtt"),):
                    if d.get(k) is not None:
                        s[f] = d[k]
                if d.get("min_rtt") is not None:
                    s["min_rtt"] = d["min_rtt"] if s["min_rtt"] is None else min(s["min_rtt"], d["min_rtt"])
                if d.get("ssthresh") is not None:
                    s["ssthresh"] = d["ssthresh"]
                if d.get("pto_count"):
                    s["pto"] = max(s["pto"], d["pto_count"])
            elif name.endswith(("loss_timer_updated", "timer_updated")) and d.get("event_type") == "expired" \
                    and d.get("timer_type", "pto") == "pto":
                s["pto"] += 1
    except OSError:
        pass
    return s


def one_run(cell, rep, client, server, size, tag, timeout):
    rundir = f"{tag}"
    rd = f"{WORK}/runs/{rundir}"
    shutil.rmtree(rd, ignore_errors=True)
    os.makedirs(f"{rd}/dl", exist_ok=True)
    for f in glob.glob(f"{WORK}/qlog/{server}/*"):
        os.remove(f)
    env, cmd = client_cmd(client, server, size, rundir)
    load = open("/proc/loadavg").read().split()[0]
    t0 = time.monotonic()
    r = dx(CLI, "timeout", "-s", "KILL", str(timeout), *cmd, env=env, timeout=timeout + 30)
    el = time.monotonic() - t0
    got = glob.glob(f"{rd}/dl/*")
    ok = r.returncode == 0 and len(got) == 1 and os.path.getsize(got[0]) == SIZES[size]
    if ok and size != "1k":
        ok = subprocess.run(["cmp", "-s", got[0], f"{WORK}/www/f{size}"]).returncode == 0
    time.sleep(1.0)
    q = {}
    srv_q = sorted(glob.glob(f"{WORK}/qlog/{server}/*"), key=os.path.getsize, reverse=True)
    if srv_q and size != "1k":
        q["server"] = summarize_qlog(srv_q[0])
        os.makedirs(f"{WORK}/keep", exist_ok=True)
    cl_q = glob.glob(f"{rd}/*.sqlog") + glob.glob(f"{rd}/**/*.qlog", recursive=True) + glob.glob(f"{rd}/*.qlog")
    if cl_q and size != "1k":
        q["client"] = summarize_qlog(max(cl_q, key=os.path.getsize))
    keep = os.environ.get("BD_KEEP_QLOG")  # a directory: every run's raw qlogs, gzipped, for a slow run's post-mortem
    if keep and size != "1k":
        import gzip
        os.makedirs(keep, exist_ok=True)
        for role, files in (("server", srv_q[:1]), ("client", cl_q[:1])):
            for f in files:
                with open(f, "rb") as src, gzip.open(f"{keep}/{cell}_{client}_{server}_{size}_r{rep}_{role}.qlog.gz", "wb") as dst:
                    shutil.copyfileobj(src, dst)
    shutil.rmtree(rd, ignore_errors=True)
    return dict(cell=cell, rep=rep, client=client, server=server, size=size, rc=r.returncode, ok=ok, secs=round(el, 3),
                load=load, qlog=q, tail=(r.stdout + r.stderr)[-300:] if not ok else "")


def cmd_run(a):
    rtts = [float(x) for x in a.rtt.split(",")]
    losses = [float(x) for x in a.loss.split(",")]
    cells = [(r, 0, l) for r in rtts for l in losses]
    if a.jitter_row:
        cells.append((100.0, 40.0, 0.5))
    sizes = [(s.split(":")[0], int(s.split(":")[1])) for s in a.sizes.split(",")]
    servers = a.servers.split(",")
    clients = a.clients.split(",")
    os.makedirs(a.out, exist_ok=True)
    rng = random.Random(a.seed)
    made = setup(servers)
    try:
        with open(f"{a.out}/results.jsonl", "a") as out:
            for (rtt, jit, loss) in cells:
                netem(rtt, jit, loss, a.rate, a.mtu)
                cell = f"rtt{rtt:g}_jit{jit:g}_loss{loss:g}"
                reps = max(n for _, n in sizes)
                for rep in range(reps):
                    for size, n in sizes:
                        if rep >= n:
                            continue
                        combos = [(c, s) for c in clients for s in servers]
                        rng.shuffle(combos)
                        for c, s in combos:
                            res = one_run(cell, rep, c, s, size, f"{c}-{s}-{size}", a.timeout * (3 if size == "50m" else 1))
                            res.update(rtt=rtt, jitter=jit, loss=loss)
                            out.write(json.dumps(res) + "\n")
                            out.flush()
                            print(cell, rep, c, s, size, res["ok"], res["secs"], flush=True)
    finally:
        teardown()
        shutil.rmtree(f"{WORK}/runs", ignore_errors=True)


def cmd_table(a):
    rows = [json.loads(l) for l in open(a.file)]
    base = {}
    for r in rows:
        if r["size"] == "1k" and r["ok"]:
            base.setdefault((r["cell"], r["client"], r["server"]), []).append(r["secs"])
    groups = {}
    for r in rows:
        if r["size"] != "1k":
            groups.setdefault((r["cell"], r["size"], r["client"], r["server"]), []).append(r)
    print("cell | size | client>server | n ok | secs min/med/max | goodput MiB/s (med) | srv lost/pto/maxcwnd KB (med)")
    for k in sorted(groups):
        rs = groups[k]
        ok = [r["secs"] for r in rs if r["ok"]]
        b = statistics.median(base.get((k[0], k[2], k[3]), [0]))
        sz = SIZES[k[1]] / 1048576
        if ok:
            med = statistics.median(ok)
            gp = sz / max(med - b, 0.001)
            q = [r["qlog"]["server"] for r in rs if r["qlog"].get("server")]
            qs = "/".join(str(round(statistics.median(x[f] for x in q) / (1024 if f == "max_cwnd" else 1))) for f in ("lost", "pto", "max_cwnd")) if q else "-"
            print(f"{k[0]} | {k[1]} | {k[2]}>{k[3]} | {len(ok)}/{len(rs)} | {min(ok):.1f}/{med:.1f}/{max(ok):.1f} | {gp:.2f} | {qs}")
        else:
            print(f"{k[0]} | {k[1]} | {k[2]}>{k[3]} | 0/{len(rs)} | - | - | -")


def main():
    p = argparse.ArgumentParser()
    sp = p.add_subparsers(dest="cmd", required=True)
    r = sp.add_parser("run")
    r.add_argument("--out", required=True)
    r.add_argument("--rtt", default="20,100,300,600")
    r.add_argument("--loss", default="0,0.5,1,2")
    r.add_argument("--jitter-row", action="store_true")
    r.add_argument("--sizes", default="1k:2,10m:5")
    r.add_argument("--servers", default="qgo,quiche")
    r.add_argument("--clients", default="jvm,qgo")
    r.add_argument("--rate", default="100mbit", help="egress rate of the server side, '' for none")
    r.add_argument("--mtu", type=int, default=0, help="eth0 MTU of both containers, 0 leaves the network's own")
    r.add_argument("--timeout", type=int, default=150)
    r.add_argument("--seed", type=int, default=1)
    t = sp.add_parser("table")
    t.add_argument("file")
    a = p.parse_args()
    cmd_run(a) if a.cmd == "run" else cmd_table(a)


if __name__ == "__main__":
    main()
