import re, sys
args = sys.argv[1:]
cur = args[0]
stable_only = "--stable" in args
same_major = "--same-major" in args
RANK = {"alpha": 0, "beta": 1, "rc": 2}
def key(v):
    m = re.fullmatch(r"(\d+)\.(\d+)\.(\d+)(?:-(alpha|beta|rc)\.?(\d*))?", v.strip(), re.I)
    if not m:
        return None
    q = m.group(4)
    return (int(m.group(1)), int(m.group(2)), int(m.group(3)), RANK[q.lower()] if q else 3, int(m.group(5) or 1) if q else 0)
ck = key(cur)
best = None
for line in sys.stdin:
    v = line.strip()
    k = key(v)
    if k is None or (stable_only and k[3] != 3) or (same_major and ck and k[0] != ck[0]):
        continue
    if ck is not None and k <= ck:
        continue
    if best is None or k > best[0]:
        best = (k, v)
if best:
    print(best[1])
