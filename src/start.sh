#!/system/bin/sh
# Runs on the phone as the shell user: brings up the hotspot and the panel without a computer. The app calls it over wireless debugging.
DIR=/data/local/tmp/phone-switch
export CLASSPATH=/data/local/tmp/phone-switch.jar
mhz=$(cmd wifi status | sed -nE 's/.*Frequency: ([0-9]+)MHz.*/\1/p' | head -1)
UPLINK_5GHZ=0; [ "${mhz:-0}" -lt 4000 ] || UPLINK_5GHZ=1
export UPLINK_5GHZ
if ! dumpsys tethering 2>/dev/null | grep -qE '^ *(ap|wlan|softap)[a-z0-9_]* - TetheredState'; then # the interface name depends on the phone
  app_process / PhoneSwitch start < $DIR/settings || exit 1
fi
if ! pidof phone-switch-panel >/dev/null; then
  setsid nohup app_process / --nice-name=phone-switch-panel PhoneSwitch panel $DIR >$DIR/panel.log 2>&1 </dev/null &
  sleep 3
  pidof phone-switch-panel >/dev/null || { tail -1 $DIR/panel.log; exit 1; }
fi
echo started=ok
