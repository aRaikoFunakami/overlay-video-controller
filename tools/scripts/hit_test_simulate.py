# Mirrors HookService.hit() over a uiautomator dump: python3 -I hit.py dump.xml x,y ...
import re,sys,xml.etree.ElementTree as ET
def inside(n,x,y):
    x1,y1,x2,y2=map(int,re.findall(r'-?\d+',n.get('bounds'))); return x1<=x<x2 and y1<=y<y2
def hit(n,x,y):
    kids=[(i,c) for i,c in enumerate(n.findall('node')) if inside(c,x,y)]
    kids.sort(key=lambda p:(int(p[1].get('drawing-order') or 0),p[0]),reverse=True)
    for _,c in kids:
        h=hit(c,x,y)
        if h is not None: return h
    return n if n.get('clickable')=='true' and n.get('visible-to-user','true')=='true' else None
root=ET.parse(sys.argv[1]).getroot()
top=[c for c in root.findall('node')][0]
for p in sys.argv[2:]:
    x,y=map(int,p.split(','))
    h=hit(top,x,y)
    print(p,'->',None if h is None else ((h.get('resource-id') or '').split('/')[-1], (h.get('content-desc') or h.get('text') or '')[:50]))
