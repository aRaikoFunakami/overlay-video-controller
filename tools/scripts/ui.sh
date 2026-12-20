# ui.sh <name>: dump UI to <name>.xml and list clickable nodes with their texts
T(){ adb shell "$@"; } # device: ANDROID_SERIAL
T uiautomator dump /sdcard/u.xml >/dev/null; T cat /sdcard/u.xml > "$1.xml"
python3 -I -c "
import re,sys,xml.etree.ElementTree as ET
r=ET.parse(sys.argv[1]).getroot()
print('pkg', r.find('node').get('package'))
for n in r.iter('node'):
  ts=[x for c in n.iter('node') for x in (c.get('text'),c.get('content-desc')) if x]
  if n.get('clickable')=='true' or (n.get('resource-id') or '').endswith('content_preview_text'): print(n.get('bounds'), (n.get('resource-id') or '').split('/')[-1], [t[:40] for t in ts[:4]])
" "$1.xml"
