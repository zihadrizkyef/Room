# Per sesi Oppo: loss per menit Oppo<-Redmi vs Oppo<-M11, plus RTT M11 & RSSI; korelasi.
import sys,re,datetime as dt
kv=re.compile(r'(\w+)=(\S+)')
def load(path):
    M={}; prev={}
    for ln in open(path,encoding='utf-8',errors='replace'):
        p=ln.rstrip('\n').split(' ',2)
        if len(p)<3 or p[1]=='EVT': continue
        t=int(p[0]); d=dict(kv.findall(p[2])); m=t//60000
        r=M.setdefault(m,{'rssi':[],'sent':0,'n':0})
        if p[1]=='S':
            r['n']+=1; r['sent']+=int(d.get('sent',0))
            if d.get('rssi','null')!='null': r['rssi'].append(int(d['rssi']))
        else:
            n=d['name'][:5]; lost=int(d['rxLost']); dl=max(0,lost-prev.get(d['id'],lost)); prev[d['id']]=lost
            q=r.setdefault(n,[0,0]); q[0]+=int(d['rx']); q[1]+=dl
    return M
for path in sys.argv[1:]:
    M=load(path); good=bad=0; rows=[]
    for m,r in sorted(M.items()):
        cells=[]
        for n in ('Redmi','Galax'):
            q=r.get(n)
            if q and q[0]+q[1]>200: cells.append(100*q[1]/(q[0]+q[1]))
            else: cells.append(None)
        rows.append((m,cells,min(r['rssi']) if r['rssi'] else None, r['sent']/max(1,r['n'])))
    both=[(a,b) for _,(a,b),_,_ in rows if a is not None and b is not None]
    hi=sum(1 for a,b in both if a>30 and b>30); lo=sum(1 for a,b in both if a<10 and b<10); mix=len(both)-hi-lo
    print(path.split('/')[-1][5:24], f"minutes both-bad={hi} both-good={lo} mixed={mix}")
