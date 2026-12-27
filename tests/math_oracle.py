import math,sys
from pathlib import Path
lines=['func close(x,y) { return math.abs(x-y) <= 0.000000001*math.max(1,math.abs(y)) }']
expected=[]
for name,values in {
  'sin':[-5.75,0,23.125], 'cos':[-0.75,0,12.375], 'tan':[-0.75,0,1.25],
  'atan':[-13.5,0,0.375], 'asin':[-1,0.875,1], 'acos':[-1,-0.375,1],
  'exp':[-4.125,0,5.5], 'ln':[0.125,1,35.75], 'log':[0.75,10,1024]
}.items():
    for x in values:
        value=getattr(math,{'log':'log10','ln':'log'}.get(name,name))(x)
        lines.append(f'io.println(close(math.{name}({x}),{value:.16f}))')
        expected.append('true')
for expr,msg in [('math.log(1,1)','log base'),('math.asin(2)','asin domain'),('math.tan(math.pi/2)','tan pole'),('math.sqrt(1,33)','sqrt domain'),('math.exp(65)','exp range')]:
    lines.append('try { '+expr+' } catch err { io.println(err) }')
    expected.append(msg)
Path(sys.argv[1]).write_text('\n'.join(lines))
print(r'\n'.join(expected))
