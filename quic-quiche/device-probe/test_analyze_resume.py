"""analyze.py on a walk that was relaunched (RESUME), has two Wi-Fi networks of one class, and reports p95.

Synthetic logs only; documentation addresses only.
"""
import os
import re
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from test_analyze import analyze  # noqa: E402

NET_A = "wifi/private/aaaa11"
NET_B = "wifi/private/bbbb22"


def os_net(net):
    return f"state=Routable|Link:Wifi:1|Confirmed v4=SiteLocal v6=LinkLocal net={net} links=wlan0=192.0.2.6"


def walk(resume_at=None, gap_ms=20_000):
    """One lane (v4) for 300 s: Wi-Fi A, then Wi-Fi B at 100 s with a migration, an echo every second.
    With resume_at, the app is relaunched there: the lane's connection ends and a new CONNECT-ATTEMPT n=1 follows."""
    lines = []

    def at(t, lane, body):
        lines.append((t, f"t={t}ms lane={lane} {body}"))

    at(0, "run", "START device=ios targets=192.0.2.1:44433/v4 minutes=5 echoIntervalMs=1000 qlog=off")
    at(1, "run", "LANES v4=192.0.2.1:44433")
    at(2, "run", f"OS-NET {os_net(NET_A)}")
    at(100_000, "run", f"OS-NET {os_net(NET_B)}")
    at(10, "v4", "CONNECT-ATTEMPT n=1 target=192.0.2.1:44433 family=v4")
    at(50, "v4", "CONNECTED session=aa wire=aa alpn=test")
    at(100_010, "v4", "PATH Probing(endpoint=198.51.100.2:5000)")
    at(100_090, "v4", "PATH Migrated(endpoint=198.51.100.2:5000)")
    at(100_091, "v4", "MIGRATION-ATTEMPT n=1 outcome=Succeeded tookMs=80")
    for k in range(1, 300):
        t = k * 1000
        if resume_at is not None and resume_at - gap_ms <= t < resume_at + gap_ms * 2:
            continue
        # round trips 10..100 ms on A, 200..2000 ms on B so each network's percentiles differ
        rtt = 10 + (k % 10) * 10 if t < 100_000 else 200 + (k % 10) * 200
        at(t, "v4", f"ECHO-OK seq={k} rtt={rtt}ms pending=0B")
    if resume_at is not None:
        at(resume_at - gap_ms + 500, "v4", "PATH Probing(endpoint=198.51.100.9:5001)")
        at(resume_at - gap_ms + 900, "v4", "CONNECTION-DEAD relaunch")
        at(resume_at, "run", "RESUME reason=relaunch minutesLeft=3 targets=192.0.2.1:44433/v4 build=0000000 diskFreeMb=1")
        at(resume_at + 1, "run", "LANES v4=192.0.2.1:44433")
        at(resume_at + 10, "v4", "CONNECT-ATTEMPT n=1 target=192.0.2.1:44433 family=v4")
        at(resume_at + 60, "v4", "CONNECTED session=bb wire=bb alpn=test")
    at(300_000, "run", "DONE attempts=1 lanes=1 log=x")
    return "".join(l + "\n" for _, l in sorted(lines, key=lambda e: e[0]))


class ResumeTests(unittest.TestCase):
    def test_a_resume_is_listed_and_its_connections_are_told_apart_by_run(self):
        out = analyze(walk(resume_at=200_000))

        self.assertIn("resumes: 1", out)
        self.assertIn("t+200s reason=relaunch minutesLeft=3", out)
        self.assertRegex(out, r"connection 1 \[attempt 1, v4, run 1\]")
        self.assertRegex(out, r"connection 2 \[attempt 1, v4, run 2\]")
        self.assertIn("attempts=2 established=2", out)

    def test_a_log_with_no_resume_has_no_resume_section_and_no_run_tag(self):
        out = analyze(walk())

        self.assertNotIn("resumes:", out)
        self.assertNotIn(", run 1]", out)

    def test_a_handoff_before_and_after_a_resume_is_one_handoff(self):
        # Path activity at 180.5 s, the relaunch's connect at 200 s: 20 s apart, but force it past the
        # ordinary 30 s window by pushing the relaunch out.
        out = analyze(walk(resume_at=260_000, gap_ms=75_000))
        handoffs = out[out.index("paired handoffs"):]
        rows = [l for l in handoffs.splitlines() if re.match(r"\s+#\d+ t\+", l)]

        self.assertEqual(2, len(rows), handoffs)  # the Wi-Fi switch, then probe + death + relaunch connect
        self.assertIn("spans resume", rows[1])
        self.assertIn("CONNECTION-DEAD", rows[1])
        self.assertIn("reconnect×1", rows[1])

    def test_a_relaunch_connect_alone_is_still_reported_without_a_resume_it_is_not(self):
        with_resume = analyze(walk(resume_at=200_000))
        without = analyze(walk())

        self.assertIn("reconnect×1", with_resume[with_resume.index("paired handoffs"):])
        self.assertNotIn("reconnect", without[without.index("paired handoffs"):])


class NetworkTests(unittest.TestCase):
    def test_two_wifi_networks_of_one_class_are_two_networks_by_their_net_ids(self):
        out = analyze(walk())

        self.assertIn(f"{NET_A} -> {NET_B}", out)
        self.assertIn("wifi/private is 2 different networks: aaaa11, bbbb22", out)
        self.assertRegex(out, rf"{NET_A}\s+n=\d+")
        self.assertRegex(out, rf"{NET_B}\s+n=\d+")

    def test_rtt_per_network_reports_p95_beside_the_other_percentiles(self):
        out = analyze(walk())
        row = next(l for l in out.splitlines() if NET_B in l and "p50=" in l)

        self.assertRegex(row, r"p50=\d+ms p90=\d+ms p95=\d+ms p99=\d+ms")
        p = {k: int(v) for k, v in re.findall(r"p(\d+)=(\d+)ms", row)}
        self.assertLessEqual(p["50"], p["90"])
        self.assertLessEqual(p["90"], p["95"])
        self.assertLessEqual(p["95"], p["99"])
        # B's round trips are 200..2000 ms in steps of 200: nearest-rank p95 is the top step.
        self.assertEqual(2000, p["95"])


if __name__ == "__main__":
    unittest.main()
