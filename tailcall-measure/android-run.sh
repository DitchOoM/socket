#!/bin/zsh
# Measurement only. Usage: android-run.sh <run.sh out dir> <emulator serial>   (hold the device lock around it: see withlock.py)
OUT=${1:?}; SER=${2:?}; case $SER in emulator-*) ;; *) echo "emulators only"; exit 2;; esac
adbx() { $HOME/Library/Android/sdk/platform-tools/adb -s $SER "$@"; }; cd $OUT
shapes=(class-tail-send lambda-tail-send helper-tail-send)
one() { # apk mode
  local apk=$1 mode=$2
  adbx uninstall tailcall.m >/dev/null 2>&1; adbx install -r $apk.apk >/dev/null || return
  case $mode in
    jit) ;;
    aot) adbx shell cmd package compile -f -m speed tailcall.m >/dev/null ;;
    profile) ;; # handled below
  esac
  for sh in $shapes; do
    if [ $mode = profile ]; then
      # ART's own recorded profile of a first run, then speed-profile: what a baseline profile seeds at install
      adbx logcat -c; adbx shell am start -W -n tailcall.m/drv.TailActivity --es shape $sh >/dev/null
      for i in {1..60}; do adbx logcat -d -s TAILCALL | grep -q "DONE" && break; sleep 1; done
      pid=$(adbx shell pidof tailcall.m); adbx shell kill -10 $pid; sleep 3; adbx shell am force-stop tailcall.m
      adbx shell cmd package compile -f -m speed-profile tailcall.m >/dev/null
    fi
    adbx logcat -c; adbx shell am start -W -n tailcall.m/drv.TailActivity --es shape $sh >/dev/null
    for i in {1..90}; do adbx logcat -d -s TAILCALL | grep -q "DONE\|failed" && break; sleep 1; done
    echo "$apk\t$mode\t$(adbx logcat -d -s TAILCALL | grep -E 'ALLOC|failed' | sed 's/.*TAILCALL *: //' | tr '\t' ' ')"
    adbx shell am force-stop tailcall.m
  done
}
for apk in d8-default d8-off r8-plain r8-dontopt; do for mode in jit aot profile; do one $apk $mode; done; done
