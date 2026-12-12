#!/usr/bin/env python3 -I
"""S0 baseline driver of the one-UDP-engine stages: interleaved rounds of the knbench wire and loopback benchmarks over ssh.

Run from any machine that can ssh to the rigs. Nothing about the rigs is in this file: they come from a JSON config
(--config), whose shape is in docs/perf-log.md ("UDP engine baseline") and whose copy with the real names stays private.

  run.py --config rigs.json --out <dir> [--rounds 5] [--rows a,b|all] [--benches x,y|all]

Each round runs every row once, the rows in a rotated order (round r starts at row r mod n), and every benchmark of a row in
its own client process against one fresh `knbench --serve` process, so the heap and the collector start fresh. Before and after
each benchmark the load of both machines and the server's CPU time are read. One JSON line a benchmark goes to <out>/runs.jsonl;
rounds already there are skipped, so a stopped run continues. <out>/summary.md is made by summary.py.

Config: {"hosts": {name: {"ssh": alias (or "local": true for the machine running this script), "dir": remote dir with certs/ jvm/ knbench.kexe, "java_home": ..., "pin": "4-11"|"",
 "os": "linux"|"mac", "nice": 0}}, "rows": [{"name", "client": host, "client_impl": "jvm"|"kn", "server": host,
 "server_impl": "jvm"|"kn", "server_addr": address the client dials and the server binds, "port": n,
 "benches": [...]}], "loopback": [{"name", "host", "impl", "benches": [...]}]}
"""
import argparse, json, os, re, subprocess, sys, time

WIRE = ["wireQuicBulk", "wireQuicRtt64", "wireQuicHandshake1", "wireQuicHandshake8", "wireQuicPeers256", "wireTcpBulk", "wireUdpEcho64", "wireUdpWindow64"]


ALLOC = {"wireQuicRtt64", "wireUdpEcho64", "wireUdpWindow64", "udpEcho64", "udpEcho64V6"}  # the others' allocation pass would double their run time


def ssh(host, cmd, timeout=600):
    # macOS gives ssh sessions 256 descriptors and the library refuses a many-peer cell under that: every command runs with a raised soft limit.
    cmd = "ulimit -n 10240 2>/dev/null; " + cmd
    if host.get("local"):
        return subprocess.run(["bash", "-c", cmd], capture_output=True, text=True, timeout=timeout)
    return subprocess.run(["ssh", "-o", "BatchMode=yes", "-o", "ConnectTimeout=15", host["ssh"], cmd], capture_output=True, text=True, timeout=timeout)


def launcher(host, impl):
    d = host["dir"]
    env = f'env JAVA_HOME={host["java_home"]} ' if host.get("java_home") else ""
    exe = f"{env}{d}/jvm/knbench-jvm.sh" if impl == "jvm" else f"{d}/knbench.kexe"
    pre = ""
    if host.get("nice"):
        pre += f"nice -n {host['nice']} "
    if host.get("pin"):
        pre += f"taskset -c {host['pin']} "
    return pre + exe


def load(host):
    r = ssh(host, "uptime", 30)
    m = re.search(r"load averages?: ([\d.]+),? ([\d.]+),? ([\d.]+)", r.stdout)
    return m.group(1) if m else "?"


def cpu_seconds(host, pid):
    r = ssh(host, f"ps -o time= -p {pid}", 30)
    t = r.stdout.strip()
    if not t:
        return None
    # [[dd-]hh:]mm:ss[.cc]
    days = 0
    if "-" in t:
        d, t = t.split("-", 1); days = int(d)
    parts = [float(x) for x in t.split(":")]
    s = 0.0
    for p in parts:
        s = s * 60 + p
    return s + days * 86400


def start_server(host, impl, certs, addr, port):
    log = f'{host["dir"]}/serve.log'
    cmd = f'rm -f {log}; nohup {launcher(host, impl)} --serve --cert-dir {certs} --bind {addr} --port {port} > {log} 2>&1 & echo $!'
    pid = ssh(host, cmd, 60).stdout.strip().splitlines()[-1]
    for _ in range(60):
        time.sleep(1)
        if "KNB-SERVING" in ssh(host, f"cat {log}", 30).stdout:
            return pid
    ssh(host, f"kill {pid}", 30)
    raise RuntimeError(f"server on {host.get('ssh', 'local')} did not start: " + ssh(host, f"tail -5 {log}", 30).stdout)


def stop_server(host, pid):
    # TERM, wait until the process (and so its sockets) is gone, KILL it only if it will not go: our own pid, started by this run.
    ssh(host, f"kill {pid}; for i in $(seq 1 40); do kill -0 {pid} 2>/dev/null || exit 0; sleep 0.5; done; kill -9 {pid}; sleep 1", 60)


def run_bench(chost, cimpl, bench, args, timeout=900):
    cmd = f'{launcher(chost, cimpl)} --bench {bench} --cert-dir {chost["dir"]}/certs {args} {"" if bench in ALLOC else "--no-alloc "}--warmup-ms 2000 --iterations 5 --iteration-ms {2000 if bench == "wireQuicBulk" else 1000}'
    r = ssh(chost, cmd, timeout)
    lines = [l for l in r.stdout.splitlines() if l.startswith("KNB-JSON ")]
    extra = [l for l in r.stdout.splitlines() if l.startswith("# ")]
    if not lines:
        return None, r.stdout[-400:] + r.stderr[-400:]
    return json.loads(lines[0][9:]), extra


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--config", required=True); ap.add_argument("--out", required=True)
    ap.add_argument("--rounds", type=int, default=5); ap.add_argument("--rows", default="all"); ap.add_argument("--benches", default="all")
    a = ap.parse_args()
    cfg = json.load(open(a.config)); H = cfg["hosts"]
    os.makedirs(a.out, exist_ok=True)
    runs = os.path.join(a.out, "runs.jsonl")
    done = set()
    if os.path.exists(runs):
        for l in open(runs):
            j = json.loads(l); done.add((j["round"], j["row"], j["bench"]))
    rows = [r for r in cfg["rows"] if a.rows == "all" or r["name"] in a.rows.split(",")]
    lbs = [r for r in cfg.get("loopback", []) if a.rows == "all" or r["name"] in a.rows.split(",")]
    for rnd in range(1, a.rounds + 1):
        order = rows[(rnd - 1) % max(len(rows), 1):] + rows[:(rnd - 1) % max(len(rows), 1)] if rows else []
        for row in order:
            benches = [b for b in row.get("benches", WIRE) if a.benches == "all" or b in a.benches.split(",")]
            todo = [b for b in benches if (rnd, row["name"], b) not in done]
            if not todo:
                continue
            ch, sh = H[row["client"]], H[row["server"]]
            # A fresh port set every round: a server without SO_REUSEADDR (Kotlin/Native) cannot rebind the previous round's TCP port while it is in TIME_WAIT.
            row = dict(row, port=row["port"] + 5 * rnd + 300)
            for attempt in range(3):  # a port still in TIME_WAIT (Kotlin/Native servers do not set SO_REUSEADDR): move to another and retry
                try:
                    pid = start_server(sh, row["server_impl"], sh["dir"] + "/certs", row["server_addr"], row["port"])
                    break
                except RuntimeError:
                    if attempt == 2:
                        raise
                    row = dict(row, port=row["port"] + 50)
            try:
                for b in todo:
                    lc0, ls0 = load(ch), load(sh)
                    c0 = cpu_seconds(sh, pid)
                    res, extra = run_bench(ch, row["client_impl"], b, f'--host {row["server_addr"]} --port {row["port"]}')
                    c1 = cpu_seconds(sh, pid)
                    rec = {"round": rnd, "row": row["name"], "bench": b, "load_client": lc0, "load_server": ls0,
                           "server_cpu_s": None if c0 is None or c1 is None else round(c1 - c0, 2), "result": res, "note": extra if res else extra}
                    open(runs, "a").write(json.dumps(rec) + "\n")
                    print(f"round {rnd} {row['name']} {b} {'ok' if res else 'NO RESULT'}", flush=True)
            finally:
                stop_server(sh, pid)
        for lb in lbs:
            h = H[lb["host"]]
            for b in lb["benches"]:
                if a.benches != "all" and b not in a.benches.split(","):
                    continue
                if (rnd, lb["name"], b) in done:
                    continue
                l0 = load(h)
                res, extra = run_bench(h, lb["impl"], b, "")
                open(runs, "a").write(json.dumps({"round": rnd, "row": lb["name"], "bench": b, "load_client": l0, "load_server": l0, "server_cpu_s": None, "result": res, "note": extra}) + "\n")
                print(f"round {rnd} {lb['name']} {b} {'ok' if res else 'NO RESULT'}", flush=True)
    subprocess.run([sys.executable, "-I", os.path.join(os.path.dirname(os.path.abspath(__file__)), "summary.py"), runs], stdout=open(os.path.join(a.out, "summary.md"), "w"))


main()
