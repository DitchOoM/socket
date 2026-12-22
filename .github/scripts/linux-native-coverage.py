#!/usr/bin/env python3
"""Every linuxX64Test task the build knows is run by the linux-native-tests job or named, with a reason, as run elsewhere.

    linux-native-coverage.py <known-tasks-file> <workflow.yaml> <elsewhere-file> [<job>]

<known-tasks-file> is the output of `./gradlew linuxX64Test -m` on a Linux host (Apple hosts do not declare the Linux
targets, so they cannot list them). <elsewhere-file> has one `:module:linuxX64Test  # reason` per line. Fails when
  * a known task is neither run by the job nor listed (a new module forgot its Linux tests),
  * a listed task is not known any more, or is also run by the job (a stale or contradictory entry).
"""
import re
import sys

TASK = re.compile(r"(?<![\w:-])((?::[A-Za-z0-9_-]+)?:linuxX64Test)(?![\w-])")


def known(path):
    return {m.group(1) for line in open(path) for m in [re.match(r"^(:(?:[A-Za-z0-9_-]+:)?linuxX64Test)\b", line)] if m}


def run_by(workflow, job):
    out, inside = set(), False
    for line in open(workflow):
        if re.match(r"^  [A-Za-z0-9_-]+:\s*$", line):
            inside = line.strip() == job + ":"
            continue
        if inside and not line.lstrip().startswith("#"):
            out.update(TASK.findall(line))
    return out


def elsewhere(path):
    out = {}
    for line in open(path):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        task, _, why = line.partition("#")
        out[task.strip()] = why.strip()
    return out


def main():
    if len(sys.argv) < 4:
        sys.stderr.write(__doc__)
        return 2
    kn, ran, els = known(sys.argv[1]), run_by(sys.argv[2], sys.argv[4] if len(sys.argv) > 4 else "linux-native-tests"), elsewhere(sys.argv[3])
    problems = []
    if not kn:
        problems.append("the known-tasks file lists no linuxX64Test task: it was not produced on a Linux host")
    for t in sorted(kn - ran - set(els)):
        problems.append("%s exists but no job runs it and it is not listed as run elsewhere" % t)
    for t in sorted(set(els) - kn):
        problems.append("%s is listed as run elsewhere but the build no longer has it" % t)
    for t in sorted(set(els) & ran):
        problems.append("%s is both run by the job and listed as run elsewhere" % t)
    for t in sorted(t for t, why in els.items() if not why):
        problems.append("%s is listed without a reason" % t)
    for t in sorted(ran - kn):
        problems.append("%s is run by the job but the build does not know it" % t)
    for p in problems:
        print("linux-native-coverage: " + p)
    print("linux-native-coverage: %d known, %d run by the job, %d elsewhere, %d problems" % (len(kn), len(ran & kn), len(els), len(problems)))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
