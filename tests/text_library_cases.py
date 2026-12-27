import random,json,sys
rng=random.Random(1729)
alphabet='Aé中😀𐐨σa-💙ø'
expected=[]
with open(sys.argv[1],'w') as f:
    for n in (0,1,2,3,8,15,31,50):
        s=''.join(rng.choice(alphabet) for _ in range(n))
        delim=rng.choice(['a','😀','-','ø','AB','中'])
        rep='🐦'
        q=lambda x:json.dumps(x,ensure_ascii=False)
        f.write(f's={q(s)}; d={q(delim)}; r={q(rep)}; io.println(string.encode(s)); io.println(string.decode(string.encode(s))==s); io.println(string.join(string.split(s,d),d)==s); io.println(string.encode(string.replace(s,d,r)))\n')
        expected.extend([str(list(s.encode())), 'true','true',str(list(s.replace(delim,rep).encode()))])
print(r'\n'.join(expected))
