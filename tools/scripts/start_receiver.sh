# start_receiver.sh <serial>: opens the app and turns on the 受信 row (停止中 → 受信中; devlog 33) (the service is not exported, so adb cannot start it)
D=$1; A(){ timeout 20 adb -s "$D" "$@" </dev/null; }
A shell am start -n dev.overlaycontroller/.MainActivity >/dev/null; sleep 4 # a cold start right after install needs more than 2 s
A shell input swipe 1200 400 1200 1400 300; sleep 1 # back to the top: the screen keeps its scroll position
A shell uiautomator dump /sdcard/u.xml >/dev/null
xy=$(A shell cat /sdcard/u.xml | python3 -I -c "
import sys,re,xml.etree.ElementTree as ET
for n in ET.fromstring(sys.stdin.read()).iter('node'):
  if n.get('text')=='停止中':
    x1,y1,x2,y2=map(int,re.findall(r'\d+',n.get('bounds'))); print((x1+x2)//2,(y1+y2)//2)")
[ -n "$xy" ] && A shell input tap $xy; sleep 2; A shell input keyevent HOME
A logcat -d -s 'OverlayCtl:*' | grep -E "受信を開始|NSD 登録" | tail -2
