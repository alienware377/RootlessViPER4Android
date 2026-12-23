# Device commands as the module's scripts see them, for test_module.sh.
# Sourced after common/aidl_common.sh, so these replace the real ones.
#
# Time is a counter in $CLOCK: sleep advances it, date +%s reads it, so the
# crash loop window is measured the way it is on a phone, without waiting.

sleep() {
  c="$(cat "$CLOCK" 2>/dev/null)"; echo $(( ${c:-0} + ${1:-1} )) > "$CLOCK"
  # $TAP_LEFT holds a count of sleeps; when it runs out, Action is tapped
  # on $TAP_MOD, in its own process as on a phone.
  if [ -n "${TAP_LEFT:-}" ] && [ -f "$TAP_LEFT" ]; then
    tap_n=$(( $(cat "$TAP_LEFT") - 1 )); echo "$tap_n" > "$TAP_LEFT"
    [ "$tap_n" = 0 ] && ( rv4a_hand_off "$TAP_MOD" ) >/dev/null 2>&1
  fi
  return 0
}
date() { if [ "$1" = +%s ]; then cat "$CLOCK" 2>/dev/null || echo 0; else echo "t=$(cat "$CLOCK" 2>/dev/null)"; fi; }
getprop() { rv4a_getprop "$1"; }
# The real `service check` prints "Service <name>: not found" for a missing
# service, which also contains the word "found".
service() {
  case "$1" in
    check) if [ -n "$NO_FACTORY" ]; then echo "Service $2: not found"; else echo "Service $2: found"; fi ;;
    call) [ -n "$BINDER_V" ] && printf "Result: Parcel(00000000 %08x   '........')\n" "$BINDER_V" ;;
    list) [ -n "$NO_FACTORY" ] || printf '12\t%s: [android.hardware.audio.effect.IFactory]\n' "$RV4A_FACTORY" ;;
  esac
}
lshal() { [ -n "$HIDL" ] && echo "android.hardware.audio.effect@7.0::IEffectsFactory/default"; }
dumpsys() { :; }
ksud() { echo "ksud ${KSUD_VER:-1.0.5}"; }
chcon() { :; }
logcat() { echo "01-01 00:00:00.000 100 100 I RV4A-AIDL: createEffect: test line"; }
# Pops the next pid from a sequence file; the last one repeats.
pop() {
  l="$(head -n 1 "$1")"
  [ "$(wc -l < "$1")" -gt 1 ] && sed -i 1d "$1"
  echo "$l"
}
# Every lookup is counted in $LOOKUPS: a healthy HAL must not need any once the
# watch has started.
lookup() { [ -n "${LOOKUPS:-}" ] && echo "$1" >> "$LOOKUPS"; return 0; }
if [ -n "$SEQ_HOST" ]; then rv4a_factory_pid() { lookup factory; pop "$SEQ_HOST"; }; fi
pidof() { lookup "pidof $1"; case "$1" in audioserver) pop "$SEQ_AS" ;; *) pop "$SEQ_HOST" ;; esac; }
cmd() { echo "notification: $*" >> "$NOTIFY"; }
# Never a real kill: the pids here are made up and may exist on the host.
# The process is gone from the fake /proc too, as it would be on a phone.
kill() {
  echo "kill $*" >> "${KILLS:-/dev/null}"
  for a in "$@"; do pid="$a"; done
  [ -n "${RV4A_PROC:-}" ] && rm -rf "$RV4A_PROC/$pid"
  return 0
}
mount() { echo "mount $*" >> "$MOUNTS"; }
umount() { echo "umount $*" >> "$UMOUNT"; }
