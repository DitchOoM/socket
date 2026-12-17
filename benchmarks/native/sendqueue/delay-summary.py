# delay-summary.py <json...>: median [min..max] per (conns, mode): total Mbit/s (second half), per connection, kernel queue, unsent, network memory
import json,sys,statistics as S
from collections import OrderedDict
g=OrderedDict()
for f in sys.argv[1:]:
    for l in open(f):
        d=json.loads(l); g.setdefault((d['conns'],d['mode']),[]).append(d)
def f(ds,k,s=1):
    v=[d[k]/s for d in ds]; return f"{S.median(v):.4g} [{min(v):.4g}..{max(v):.4g}]"
print("conns mode rounds | total Mbit/s | per conn | read MB | queued KB | unsent KB | net mem MB mean | net peak MB | net at end MB")
for (c,m),ds in sorted(g.items(),key=lambda x:(x[0][0],['today','sndbuf','adapt'].index(x[0][1]))):
    print(c,m,len(ds),'|',f(ds,'mbps2'),'|',f(ds,'mbps2',c),'|',f(ds,'read_mb'),'|',f(ds,'mean_queued_kb'),'|',f(ds,'mean_unsent_kb'),'|',f(ds,'mean_net_kb',1024),'|',f(ds,'peak_net_kb',1024),'|',f(ds,'end_net_kb',1024))
