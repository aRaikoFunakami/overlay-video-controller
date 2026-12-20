#!/bin/zsh
# usage: p.sh cmd [arg]  -> sends command to probe and prints new log lines
a(){ adb -s ${SERIAL:?set SERIAL} shell "$@"; }
a logcat -c
a am broadcast -a probe.CMD --es cmd "$1" --es arg "'${2:-}'" >/dev/null
sleep ${WAIT:-1}
a logcat -d -s 'A11yProbe:*' | grep -v beginning | cut -c19- 
