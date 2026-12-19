import json,sys,statistics as st,collections
rows=collections.defaultdict(list); rx=collections.defaultdict(list); mc=collections.defaultdict(list); lat=[]; integ=[]
for l in open(sys.argv[1]):
    if '{' not in l: continue
    tag,j=l.split(' ',1); d=json.loads(j)
    if tag.startswith('integrity'): integ.append(d)
    elif tag.startswith('lat'): lat.append(d)
    elif tag.startswith('memcpy'): mc[d['size']].append(d)
    elif tag.startswith('rxround'): rx[(d['size'],d['rx'])].append(d)
    else: rows[(d['size'],d['mode'],d['arm'])].append(d)
def f(v,fmt="%.1f"): return (fmt+" ("+fmt+"-"+fmt+")")%(st.median(v),min(v),max(v))
ARMS=['copy','copysq','a','bq','bc','slab','free']
for size in (64,1024,65536,1048576):
    print("### size",size)
    m=mc[size]
    print("memcpy alone us: hot %s ring %s | dd_create_copy %s | dd_create_block_dtor %s | dd_subrange %s"%tuple(f([x[k] for x in m],"%.3f") for k in ('memcpy_hot_us','memcpy_ring_us','dd_create_copy_us','dd_create_block_dtor_us','dd_subrange_us')))
    base={}
    for arm in ARMS:
        b=rows[(size,'bulk',arm)]; r=rows[(size,'rt',arm)]
        if not b: continue
        mb=st.median([x['mbps'] for x in b]); cp=st.median([x['cpu_ms_per_mb'] for x in b]); p50=st.median([x['p50_us'] for x in r])
        if arm=='copy': base=(mb,cp,p50)
        rel=lambda v,b0:"%+.0f%%"%((v/b0-1)*100) if b0 else ""
        print(f"{arm:7} MB/s {f([x['mbps'] for x in b],'%.0f'):22} ({rel(mb,base[0])}) | cpu ms/MB {f([x['cpu_ms_per_mb'] for x in b],'%.3f'):26} ({rel(cp,base[1])}) | rt p50 {f([x['p50_us'] for x in r]):20} p99 {f([x['p99_us'] for x in r]):20} | rt cpu us {f([x['cpu_us_per_rt'] for x in r])} | bad {sum(x['server_bad']+x['client_bad'] for x in b+r)}")
    print("receive (copy sender; server side):")
    for k in ('full','apply','memcpy'):
        v=rx[(size,k)]
        if v: print(f"   rx={k:7} MB/s {f([x['mbps'] for x in v],'%.0f'):22} server cpu ms/MB {f([x['server_cpu_ms_per_mb'] for x in v],'%.4f')}")
print("dtor latency (separate runs):")
for d in lat: print("  ",d['arm'],d['size'],"p50 %.1f p99 %.1f max %.0f us n=%d"%(d['dtor_p50_us'],d['dtor_p99_us'],d['dtor_max_us'],d['dtor_n']))
by=collections.defaultdict(lambda:[0,0,0])
for d in integ: a=by[d['arm']]; a[0]+=1; a[1]+=d['server_bad']+d['client_bad']; a[2]+=d['server_bytes']
print("integrity:",dict(by))
