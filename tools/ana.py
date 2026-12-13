import sys, re, statistics as st, datetime as dt
kv = re.compile(r'(\w+)=(\S+)')
def ts(ms): return dt.datetime.fromtimestamp(ms/1000).strftime('%H:%M:%S')
def num(v):
    try: return float(v)
    except: return None
for path in sys.argv[1:]:
    S=[]; P={}; E=[]
    for ln in open(path, encoding='utf-8', errors='replace'):
        parts = ln.rstrip('\n').split(' ',2)
        if len(parts)<3: continue
        t=int(parts[0]); kind=parts[1]; rest=parts[2]
        if kind=='EVT': E.append((t,rest)); continue
        d=dict(kv.findall(rest)); d['t']=t
        if kind=='S': S.append(d)
        elif kind=='P': P.setdefault(d['name'],[]).append(d)
    if not S: continue
    print('='*100); print(path.split('/')[-1], ts(S[0]['t']),'-',ts(S[-1]['t']), f"{(S[-1]['t']-S[0]['t'])/60000:.1f} min, {len(S)} S lines")
    ok=[s for s in S if s['wifi']=='OK']
    ic=[s for s in S if s['intercom']=='1']
    print(f" wifiOK {len(ok)}s intercom {len(ic)}s  rssi med {st.median([int(s['rssi']) for s in S if s['rssi']!='null'])} min {min(int(s['rssi']) for s in S if s['rssi']!='null')}")
    freqs={}; 
    for s in S: freqs[s['freq']]=freqs.get(s['freq'],0)+1
    print(' freq',freqs, ' mic', {m:sum(1 for s in S if s.get('mic','?')==m) for m in set(s.get('mic','?') for s in S)})
    caplow=[s for s in ok if int(s['cap'])<45]; rg=[s for s in ok if int(s['readGapMax'])>100]; wm=[s for s in ok if int(s['writeMax'])>150]
    print(f" cap<45: {len(caplow)}s  readGap>100: {len(rg)}s  writeMax>150: {len(wm)}s  underrun last {S[-1]['underrun']} sendErr {S[-1]['sendErr']} thermal max {max(int(s['thermal']) for s in S)} screenOff {sum(1 for s in S if s['screen']=='0')}s")
    print(' sent frames total', sum(int(s['sent']) for s in S), ' muted s', sum(1 for s in S if s['muted']=='1'))
    for name,L in P.items():
        rx=sum(int(p['rx']) for p in L); tx=sum(int(p['tx']) for p in L)
        # cumulative per id -> handle resets per id
        byid={}
        for p in L: byid.setdefault(p['id'],[]).append(p)
        lost=sum(int(v[-1]['rxLost']) for v in byid.values()); mis=sum(int(v[-1]['missing']) for v in byid.values())
        late=sum(int(v[-1]['late']) for v in byid.values()); ovf=sum(int(v[-1]['ovf']) for v in byid.values()); played=sum(int(v[-1]['played']) for v in byid.values())
        reo=sum(int(v[-1]['reorder']) for v in byid.values())
        rtts=[int(p['rtt']) for p in L if p['rtt']!='null']
        lostS=sum(1 for p in L if p['lost']=='1')
        tg={}
        for p in L: tg[p['target']]=tg.get(p['target'],0)+1
        print(f"  P {name:12s} ids={len(byid)} secs={len(L)} lostSecs={lostS} tx={tx} rx={rx} rxLost={lost} ({100*lost/max(1,rx+lost):.1f}%) reorder={reo} played={played} missing={mis} ({100*mis/max(1,played):.1f}%) late={late} ovf={ovf}")
        if rtts:
            q=sorted(rtts); print(f"      rtt p50={q[len(q)//2]} p90={q[int(len(q)*.9)]} p99={q[int(len(q)*.99)]} max={q[-1]}  target dist={dict(sorted(tg.items(),key=lambda x:int(x[0])))}")
    print(' EVENTS:')
    for t,e in E: print('  ',ts(t),e)
