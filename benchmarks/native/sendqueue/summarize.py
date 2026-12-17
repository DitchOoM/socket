import json,sys,statistics as S
from collections import OrderedDict
keys=sys.argv[2].split(',') if len(sys.argv)>2 else ['mbps','mbps2','cpu_s_per_gb','peak_unsent_kb','mean_unsent_kb','mean_queued_kb','mean_net_kb','peak_net_kb','writes','queries','waits','grew','shrank']
g=OrderedDict()
for l in open(sys.argv[1]):
    d=json.loads(l); g.setdefault((d['mode'],d['n']),[]).append(d)
print('mode n rounds '+' '.join(keys)+' limit')
for (m,n),ds in g.items():
    print(m,n//1024,len(ds),*[f"{S.median([d[k] for d in ds]):.4g}[{min(d[k] for d in ds):.4g}..{max(d[k] for d in ds):.4g}]" for k in keys],[d['limit_kb'] for d in ds][-1])
