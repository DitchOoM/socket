"""python3 scripts/tests/test_test_inventory.py   (or pytest); no network, no third-party modules."""
import importlib.util
import json
import pathlib

spec = importlib.util.spec_from_file_location("ti", pathlib.Path(__file__).parents[1] / "test-inventory.py")
ti = importlib.util.module_from_spec(spec)
spec.loader.exec_module(ti)

CASE = '<testcase classname="C" name="{n}">{b}</testcase>'


def xml(root, rel, cases):
    p = root / rel
    p.parent.mkdir(parents=True, exist_ok=True)
    body = "".join(CASE.format(n=n, b=b) for n, b in cases)
    p.write_text(f"<testsuite>{body}</testsuite>")


def tree(tmp):
    xml(tmp, "lane-a/build/test-results/jvmTest/T.xml", [("a", ""), ("b", "<skipped/>"), ("c", "<failure/>")])
    xml(tmp, "lane-a/mod/build/test-results/jsNodeTest/T.xml", [("a", ""), ("a", "")])  # same id twice counts twice
    xml(tmp, "lane-b/mod/build/outputs/androidTest-results/connected/debug/T.xml", [("a", "")])
    (tmp / "junit-summary-lane-c").mkdir()
    (tmp / "junit-summary-lane-c/junit-summary.json").write_text(
        json.dumps({"job": "J", "totals": {"passed": 5, "failed": 1, "skipped": 2},
                    "tasks": [{"module": "m", "task": "jvmTest", "passed": 5, "failed": 1, "skipped": 2}]}))
    return tmp


def test_collect(tmp_path):
    rows = ti.collect([str(tree(tmp_path))])
    assert rows[("lane-a", ".", "jvmTest")] == [2, 1, 1]
    assert rows[("lane-a", "mod", "jsNodeTest")] == [2, 0, 0]
    assert rows[("lane-b", "mod", "connected/debug")] == [1, 0, 0]
    assert rows[("lane-c", ti.LANE_TOTAL, "J")] == [6, 2, 1]
    assert rows[("lane-c", "m", "jvmTest")] == [6, 2, 1]


def test_missing_target_and_lane_read_as_zero():
    before = {("l", "m", "jvmTest"): [10, 0, 0], ("l", "m", "jsNodeTest"): [3, 0, 0], ("x", "m", "t"): [1, 0, 0]}
    after = {("l", "m", "jvmTest"): [9, 0, 0], ("l", "new", "t"): [1, 0, 0]}
    drops = ti.compare(before, after)
    assert [(d[0][2], d[1], d[2]) for d in drops] == [("jsNodeTest", 3, 0), ("jvmTest", 10, 9), ("t", 1, 0)]


def test_equal_or_grown_passes():
    before = {("l", "m", "t"): [10, 1, 0]}
    assert ti.compare(before, {("l", "m", "t"): [10, 5, 0]}) == []
    assert ti.compare(before, {("l", "m", "t"): [12, 0, 0]}) == []


def test_cli_exit_codes(tmp_path):
    a, b = tmp_path / "a.tsv", tmp_path / "b.tsv"
    with open(a, "w") as f:
        ti.write_tsv({("l", "m", "t"): [2, 0, 0]}, f)
    with open(b, "w") as f:
        ti.write_tsv({("l", "m", "t"): [1, 0, 0]}, f)
    assert ti.main(["compare", str(a), str(a)]) == 0
    assert ti.main(["compare", str(a), str(b)]) == 1
    empty = tmp_path / "e.tsv"
    empty.write_text("\t".join(ti.HEADER) + "\n")
    assert ti.main(["compare", str(empty), str(a)]) == 2
    try:
        ti.main(["collect", str(tmp_path / "nothing-here")])
        raise AssertionError("a missing root must be an error")
    except SystemExit as e:
        assert e.code != 0


if __name__ == "__main__":
    import tempfile
    for name, fn in sorted(globals().items()):
        if name.startswith("test_"):
            if fn.__code__.co_argcount:
                with tempfile.TemporaryDirectory() as d:
                    fn(pathlib.Path(d))
            else:
                fn()
            print("ok", name)
