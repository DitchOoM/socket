"""server-pull.sh pulls only the server qlogs whose connection overlaps the walk's window.

Runs the real script against a directory standing in for the server's, with `ssh` and `docker` replaced by
local stand-ins, so nothing touches a network.
"""
import calendar
import os
import shutil
import stat
import subprocess
import tempfile
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "server-pull.sh")


def epoch(iso):
    return calendar.timegm(time.strptime(iso if iso.endswith("Z") else iso + "Z", "%Y-%m-%dT%H:%M:%SZ"))


def record(directory, name, started, last_written, last_time_ms=1000):
    header = (
        '\x1e{"file_schema":"urn:ietf:params:qlog:file:sequential","trace":{"common_fields":{"reference_time":'
        f'{{"clock_type":"monotonic","epoch":"unknown","wall_clock_time":"{started}.250000000Z"}}}}}}\n'
        f'\x1e{{"time":{last_time_ms},"name":"quic:packet_sent","data":{{}}}}\n'
    )
    path = os.path.join(directory, name)
    with open(path, "w") as f:
        f.write(header)
    os.utime(path, (epoch(last_written), epoch(last_written)))


FAKE_SSH = """#!/bin/bash
while [[ "$1" == -* ]]; do shift; done
shift
if [ "$#" -eq 0 ]; then exec bash -s; fi
exec bash -c "$*"
"""
FAKE_DOCKER = """#!/bin/bash
case "$1" in
  logs) echo "START build=test port=1" ;;
  inspect) echo '[{"Config":{"Image":"i","Env":[]},"Image":"sha","Created":"c","State":{"StartedAt":"s"}}]' ;;
esac
"""


@unittest.skipIf(subprocess.run(["date", "-u", "-r", "0"], capture_output=True).returncode != 0, "the script's date -u -r is BSD/macOS")
class ServerPullWindowTests(unittest.TestCase):
    def pull(self, *args):
        with tempfile.TemporaryDirectory() as tmp:
            bin_dir, server = os.path.join(tmp, "bin"), os.path.join(tmp, "server")
            os.makedirs(bin_dir)
            os.makedirs(server)
            for name, body in (("ssh", FAKE_SSH), ("docker", FAKE_DOCKER)):
                path = os.path.join(bin_dir, name)
                with open(path, "w") as f:
                    f.write(body)
                os.chmod(path, os.stat(path).st_mode | stat.S_IXUSR)
            env_file = os.path.join(tmp, "walk-server.env")
            with open(env_file, "w") as f:
                f.write("SERVER_SSH=standin\n")
            record(server, "quiche-server-old.sqlog", "2026-12-03T10:00:00", "2026-12-03T10:05:00")
            record(server, "quiche-server-walk.sqlog", "2026-12-13T18:29:21", "2026-12-13T19:36:00")
            record(server, "quiche-server-walk_seg0002.sqlog", "2026-12-13T19:36:44", "2026-12-13T22:52:00")
            record(server, "quiche-server-straddle.sqlog", "2026-12-13T10:00:00", "2026-12-13T19:00:00")
            record(server, "quiche-server-later.sqlog", "2026-12-14T09:00:00", "2026-12-14T09:10:00")
            with open(os.path.join(server, "qlog-budget.log"), "w") as f:
                f.write("budget\n")
            env = dict(os.environ, PATH=bin_dir + os.pathsep + os.environ["PATH"], WALK_SERVER_ENV=env_file,
                       SERVER_QLOG_DIR=server, SERVER_APP_DIR=tmp, SERVER_CONTAINER="x")
            before = set(os.listdir(os.path.join(HERE, "logs"))) if os.path.isdir(os.path.join(HERE, "logs")) else set()
            result = subprocess.run(["bash", SCRIPT, "t", *args], capture_output=True, text=True, env=env)
            logs = os.path.join(HERE, "logs")
            made = sorted(set(os.listdir(logs)) - before)
            self.assertTrue(made, result.stdout + result.stderr)
            out = os.path.join(logs, made[-1])
            try:
                return sorted(n for n in os.listdir(out) if n.endswith(".sqlog") or n == "qlog-budget.log"), result
            finally:
                shutil.rmtree(out)

    def test_only_connections_overlapping_the_window_are_pulled_with_all_their_segments(self):
        pulled, result = self.pull("--since", "2026-12-13T18:29:20Z", "--until", "2026-12-13T22:52:40Z")

        self.assertEqual(
            ["qlog-budget.log", "quiche-server-straddle.sqlog", "quiche-server-walk.sqlog", "quiche-server-walk_seg0002.sqlog"],
            pulled,
            result.stdout + result.stderr,
        )

    def test_the_window_comes_from_the_device_qlog_directories_when_none_is_named(self):
        with tempfile.TemporaryDirectory() as device:
            record(device, "conn-v4-0001.sqlog", "2026-12-13T18:29:21", "2026-12-13T18:29:21", last_time_ms=16_000_000)
            pulled, result = self.pull(device)

        # The device's last record is 16 000 s (4.4 h) after its first: the window ends at 22:56, not at the file's mtime.
        self.assertEqual(
            ["qlog-budget.log", "quiche-server-straddle.sqlog", "quiche-server-walk.sqlog", "quiche-server-walk_seg0002.sqlog"],
            pulled,
            result.stdout + result.stderr,
        )


if __name__ == "__main__":
    unittest.main()
