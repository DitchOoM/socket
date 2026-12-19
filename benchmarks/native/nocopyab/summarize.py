import json,sys,statistics as st,collections
rows=collections.defaultdict(list); integ=[]
for l in open(sys.argv[1]):
    if '{' not in l: continue
    tag,j=l.split(' ',1); d=json.loads(j)
    if tag.startswith('integrity'): integ.append(d); continue
    rows[(d['size'],d['mode'],d['arm'])].append(d)
def f(v,fmt="%.1f"): return (fmt+" (%s-%s)")%(st.median(v),fmt%min(v),fmt%max(v))
for size in (64,1024,65536,1048576):
    print("### size",size)
    for arm in ('copy','nocopy'):
        b=rows[(size,'bulk',arm)]; r=rows[(size,'rt',arm)]
        s=f"{arm:7} bulk MB/s {f([x['mbps'] for x in b],'%.0f')} | cpu ms/MB {f([x['cpu_ms_per_mb'] for x in b],'%.3f')} | rt p50us {f([x['p50_us'] for x in r])} p99us {f([x['p99_us'] for x in r])} | rt cpu us/rt {f([x['cpu_us_per_rt'] for x in r])}"
        print(s)
        if arm=='nocopy':
            for nm,rr in (('bulk',b),('rt',r)):
                print(f"   dtor ({nm}) p50us {f([x['dtor_p50_us'] for x in rr])} p99us {f([x['dtor_p99_us'] for x in rr])} max {max(x['dtor_max_us'] for x in rr):.0f} peak_out {f([x['peak_out'] for x in rr],'%.0f')}")
        print("   bad bytes:",sum(x['server_bad']+x['client_bad'] for x in b+r),"server_bytes_ok",all(x['server_bytes']>0 for x in b+r))
print("integrity runs",len(integ),"bad",sum(x['server_bad']+x['client_bad'] for x in integ),"bytes",sum(x['server_bytes'] for x in integ))
