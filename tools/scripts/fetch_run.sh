# fetch_run.sh x y : run the stage-3 URL fetch at (x,y) once, wait for its result line, close the picker
D=${ANDROID_SERIAL:?set ANDROID_SERIAL to the device serial}
n0=$(cat hook-session.log | grep -c 'URL取得')
adb -s $D shell am broadcast -a dev.overlaycontroller.DEBUG_HIT --ei x $1 --ei y $2 --ez fetch true >/dev/null
for i in $(seq 1 80); do
  line=$(cat hook-session.log | grep -E 'URL取得: http|URL取得: 対象外|URL取得失敗' | tail -1)
  n=$(cat hook-session.log | grep -c 'URL取得')
  last=$(cat hook-session.log | grep 'URL取得' | tail -1)
  case "$last" in *http*|*対象外*|*失敗*) [ $n -gt $n0 ] && break;; esac
  sleep 0.1
done
top=$(adb -s $D shell dumpsys activity activities | grep -m1 topResumedActivity | grep -o '/[^ ]*')
echo "($1,$2) $(echo "$last" | sed 's/.*URL取得/URL取得/') top=$top"
[ "$top" = "/.ShareActivity" ] && { adb -s $D shell input keyevent BACK; sleep 1; }
