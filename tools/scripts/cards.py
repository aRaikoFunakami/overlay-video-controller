# cards.py dump.xml : centers of clickable card nodes (same rules as classifyCard, roughly) fully on screen
import re,sys,xml.etree.ElementTree as ET
r=ET.parse(sys.argv[1]).getroot()
for n in r.iter('node'):
  if n.get('clickable')!='true': continue
  x1,y1,x2,y2=map(int,re.findall(r'\d+',n.get('bounds')))
  if x2-x1<300 or y1<250 or y2>2380: continue
  d=n.get('content-desc') or ''
  ts=[t for c in n.iter('node') for t in (c.get('text'),c.get('content-desc')) if t]
  yt=d.endswith('動画を再生') and ' - ' in d
  tv=any(re.search(r'\d{1,2}/\d{1,2}\(.\)(放送|\d{1,2}:\d{2} 終了)|^終了まで',t) for t in ts)
  if yt or tv: print((x1+x2)//2, (y1+y2)//2, (d or ts[0])[:30].replace(' ','_'))
