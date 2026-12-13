import sys, re, datetime as dt
kv = re.compile(r'(\w+)=(\S+)')
path=sys.argv[1]
rows={}  # minute -> stats
prev={}
cur_s=None
for ln in open(path,encoding='utf-8',errors='replace'):
    p=ln.rstrip('\n').split(' ',2)
    if len(p)<3 or p[1]=='EVT': continue
    t=int(p[0]); d=dict(kv.findall(p[2])); m=dt.datetime.fromtimestamp(t/1000).strftime('%H:%M')
    r=rows.setdefault(m,{'n':0,'scr':0,'sent':0,'rssi':[],'peers':{}})
    if p[1]=='S':
        r['n']+=1; r['scr']+=d['screen']=='1'; r['sent']+=int(d['sent'])
        if d['rssi']!='null': r['rssi'].append(int(d['rssi']))
    else:
        k=d['name']; pid=d['id']
        lost=int(d['rxLost']); rx=int(d['rx'])
        dl=lost-prev.get(pid,lost); prev[pid]=lost
        q=r['peers'].setdefault(k,[0,0,[]]); q[0]+=rx; q[1]+=max(0,dl)
        if d['rtt']!='null': q[2].append(int(d['rtt']))
names=sorted({k for r in rows.values() for k in r['peers']})
print('min   scr% sent/s rssi | '+' | '.join(f'{n[:8]:>8s} rx/s loss% rtt' for n in names))
for m,r in rows.items():
    if r['n']==0: continue
    out=f"{m} {100*r['scr']//r['n']:4d} {r['sent']/r['n']:6.1f} {min(r['rssi']) if r['rssi'] else 0:4d} | "
    cells=[]
    for n in names:
        q=r['peers'].get(n)
        if not q: cells.append(' '*22); continue
        tot=q[0]+q[1]; rtt=max(q[2]) if q[2] else -1
        cells.append(f"{q[0]/r['n']:6.1f} {100*q[1]/tot if tot else 0:5.0f}% {rtt:6d}")
    print(out+' | '.join(cells))
