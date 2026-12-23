#!/usr/bin/env python3
"""What the device itself said about a module's tests when the adb link broke before Gradle had heard all of it.

    python3 -I scripts/android-device-verdict.py --results <dir> --logcat <file> --journal <file> [--evidence <file>]

The instrumentation runs on the device; Gradle hears of it over adb. When that link breaks, Gradle reports the run
incomplete and fails the module, although the tests went on. The runner on the device writes its own account to the log:
"run started: N tests", a line per test, "run finished: N tests, F failed, I ignored".

Exit 0, with the tests Gradle did not hear the end of on stdout, one per line, only when ALL of this holds:
  - adb ended this module's one `am instrument` with status 255, the link's own failure;
  - Gradle's result holds no failure but that of the lost link: "Test run failed to complete", and at most the one
    test that was running then ("Test failed with status -1");
  - the device's log has exactly one run of the module, by one process that did not crash, with its end: 0 failed, no
    test named as failed, as many tests as it announced, and each of them started and finished;
  - the tests Gradle got the end of plus the ones named here are exactly the device's.
Anything else, also a log with a line missing, is exit 1 with the reason: the module stays red. Exit 2: wrong use.
"""
import argparse
import glob
import os
import re
import sys
import xml.etree.ElementTree as ET
from collections import Counter

LOST = "Test failed with status -1"
INCOMPLETE = re.compile(r"Test run failed to complete\. Expected (\d+) tests, received (\d+)")
RUN_STARTED = re.compile(r"run started: (\d+) tests$")
RUN_FINISHED = re.compile(r"run finished: (\d+) tests, (\d+) failed, (\d+) ignored$")


class StaysRed(Exception):
    pass


def need(holds, why):
    if not holds:
        raise StaysRed(why)


def gradle_results(directory):
    """(the tests Gradle heard the end of, the one it lost or None, how many it expected)."""
    files = glob.glob(os.path.join(glob.escape(directory), "TEST-*.xml"))
    need(len(files) == 1, f"{len(files)} result files in {directory}, expected one")
    heard, lost, expected = Counter(), [], []
    for case in ET.parse(files[0]).getroot().iter("testcase"):
        name = f"{case.get('name')}({case.get('classname')})"
        bad = case.findall("failure") + case.findall("error")
        if not bad:
            heard[name] += 1
            continue
        said = (bad[0].text or "").strip()
        incomplete = INCOMPLETE.fullmatch(said)
        if name == "testRunFailed(android-test)" and incomplete and len(bad) == 1:
            expected.append(int(incomplete[1]))
        elif said == LOST and len(bad) == 1:
            lost.append(name)
        else:
            raise StaysRed(f"{name} failed for a reason of its own: {said.splitlines()[0] if said else '(no text)'}")
    need(len(expected) == 1, "Gradle did not report the run as incomplete")
    need(len(lost) <= 1, f"{len(lost)} tests ended with the lost link's status, one at most can have been running")
    return heard, (lost[0] if lost else None), expected[0]


def package_of_the_broken_run(journal, tests_package_hint):
    """The test package whose one `am instrument` ended 255."""
    runs = re.compile(r"^\S+ (start|end) .* shell am instrument .* (\S+)/\S*Runner\b")
    started, broken = Counter(), Counter()
    for line in journal:
        found = runs.search(line)
        if not found:
            continue
        if found[1] == "start":
            started[found[2]] += 1
        elif " rc=255 " in line:
            broken[found[2]] += 1
    need(tests_package_hint in broken, f"adb did not break in the run of {tests_package_hint}")
    need(started[tests_package_hint] == 1 and broken[tests_package_hint] == 1,
         f"{tests_package_hint} was started {started[tests_package_hint]} times, expected once")


def device_run(log, some_tests):
    """(package, pid, its log lines, the tests it ran, the ones it ignored) of the run that holds the tests Gradle named."""
    runner = re.compile(r"^\S+ \S+ +(\d+) +\d+ [A-Z] TestRunner: (.*)$")
    # The saved log is resumed from its last line when its reader ends, so one line can stand in it twice: the same
    # time, process and text. It is one line of the device's.
    said, seen = {}, set()
    packages = {}
    for line in log:
        line = line.rstrip("\n")
        start = re.search(r" ActivityManager: Start proc (\d+):([^/ ]+)/", line)
        if start:
            packages.setdefault(start[1], set()).add(start[2])
        found = runner.match(line)
        if found and line not in seen:
            seen.add(line)
            said.setdefault(found[1], []).append(found[2])
    holds = [pid for pid, lines in said.items()
             if any(l.startswith("started: ") and l[len("started: "):] in some_tests for l in lines)]
    need(len(holds) == 1, f"{len(holds)} processes on the device ran these tests, expected one")
    pid = holds[0]
    need(len(packages.get(pid, ())) == 1, f"the log does not name one package for process {pid}")
    package = next(iter(packages[pid]))
    others = [p for p in said if p != pid and package in packages.get(p, ()) and any(RUN_STARTED.match(l) for l in said[p])]
    need(not others, f"{package} ran its tests a second time")

    lines = said[pid]
    announced = [int(m[1]) for m in map(RUN_STARTED.match, lines) if m]
    finished = [tuple(map(int, m.groups())) for m in map(RUN_FINISHED.match, lines) if m]
    need(len(announced) == 1, f"the device said {len(announced)} times that a run started, expected once")
    need(len(finished) == 1, f"the device said {len(finished)} times that the run finished, expected once")
    ran, failed, ignored = finished[0]
    need(failed == 0, f"the device counted {failed} failed tests")
    named = [l for l in lines if l.startswith("failed: ")]
    need(not named, f"the device named a failure: {named[0] if named else ''}")

    def tests(word):
        return Counter(l[len(word) + 2:] for l in lines if l.startswith(word + ": "))

    started, ended, left_out = tests("started"), tests("finished"), tests("ignored")
    need(ran + ignored == announced[0], f"the device announced {announced[0]} tests and finished {ran}, ignored {ignored}")
    need(sum(started.values()) == ran, f"the log names {sum(started.values())} started tests of {ran}")
    need(started == ended, f"started and not finished: {sorted((started - ended).elements())}")
    need(sum(left_out.values()) == ignored, f"the log names {sum(left_out.values())} ignored tests of {ignored}")
    return package, pid, ended, left_out, announced[0]


def crashes(log, pid, package):
    signs = (
        re.compile(rf"^\S+ \S+ +{pid} +\d+ F libc +: Fatal signal "),
        re.compile(rf"^\S+ \S+ +{pid} +\d+ E AndroidRuntime: FATAL EXCEPTION"),
        re.compile(rf" ActivityManager: Process {re.escape(package)} \(pid {pid}\) has died"),
        re.compile(rf" ActivityManager: Crash of app {re.escape(package)}\b"),
    )
    return [line.strip() for line in log if any(sign.search(line) for sign in signs)]


def verdict(results, logcat, journal):
    heard, lost, expected = gradle_results(results)
    reported = set(heard) | ({lost} if lost else set())
    need(reported, "Gradle got no test at all, so nothing ties its result to a run on the device")
    with open(logcat, errors="replace") as file:
        log = file.readlines()
    package, pid, ended, left_out, announced = device_run(log, reported)
    with open(journal, errors="replace") as file:
        package_of_the_broken_run(file, package)
    crash = crashes(log, pid, package)
    need(not crash, f"the process crashed: {crash[0] if crash else ''}")
    need(expected == announced, f"Gradle expected {expected} tests, the device announced {announced}")
    everything = ended + left_out
    extra = heard - everything
    need(not extra, f"Gradle has tests the device does not: {sorted(extra.elements())}")
    missing = everything - heard
    need(missing, "Gradle heard the end of every test, so the lost link explains nothing")
    need(lost is None or lost in missing, f"{lost} is not among the tests whose end Gradle did not hear")
    need(sum(heard.values()) + sum(missing.values()) == announced, "the counts do not add up")
    own = [line for line in log if re.match(rf"^\S+ \S+ +{pid} ", line) or f"{pid}:{package}/" in line]
    return package, announced, heard, sorted(missing.elements()), own


def main():
    parser = argparse.ArgumentParser(add_help=False)
    for name in ("--results", "--logcat", "--journal"):
        parser.add_argument(name, required=True)
    parser.add_argument("--evidence")
    args = parser.parse_args()
    try:
        package, announced, heard, missing, own = verdict(args.results, args.logcat, args.journal)
    except (StaysRed, OSError, ET.ParseError) as why:
        print(f"the device's log does not vouch for this run: {why}", file=sys.stderr)
        return 1
    if args.evidence:
        with open(args.evidence, "w") as file:
            file.write(f"{package}: {announced} tests on the device, 0 failed; Gradle heard the end of "
                       f"{sum(heard.values())}. Not heard:\n")
            file.writelines(f"  {test}\n" for test in missing)
            file.write("--- every line of that process in the device's log ---\n")
            file.writelines(own)
    print("\n".join(missing))
    return 0


if __name__ == "__main__":
    sys.exit(main())
