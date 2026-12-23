# Device commands as the module's scripts see them, for test_module.sh.
# Sourced after common/aidl_common.sh, so these replace the real ones.
#
# Time is a counter in $CLOCK: sleep advances it, date +%s reads it, so the
# crash loop window is measured the way it is on a phone, without waiting.
#
# $EVENTS, when set, holds "<time> <commands>" lines. A sleep that reaches a
# line's time runs it in the shell under test, so a process can die, come
# back or register later, the way it does on a phone.

sleep() {
  c="$(cat "$CLOCK" 2>/dev/null)"; echo $(( ${c:-0} + ${1:-1} )) > "$CLOCK"
  # $TAP_LEFT holds a count of sleeps; when it runs out, Action is tapped
  # on $TAP_MOD, in its own process as on a phone.
  if [ -n "${TAP_LEFT:-}" ] && [ -f "$TAP_LEFT" ]; then
    tap_n=$(( $(cat "$TAP_LEFT") - 1 )); echo "$tap_n" > "$TAP_LEFT"
    [ "$tap_n" = 0 ] && ( rv4a_hand_off "$TAP_MOD" ) >/dev/null 2>&1
  fi
  events
  return 0
}
events() {
  [ -n "${EVENTS:-}" ] && [ -s "$EVENTS" ] || return 0
  c="$(cat "$CLOCK")"
  while read -r et ecmd; do
    if [ "$et" -le "$c" ]; then eval "$ecmd" >&2; else echo "$et $ecmd"; fi
  done < "$EVENTS" > "$EVENTS.next"
  mv -f "$EVENTS.next" "$EVENTS"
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
# dumpsys --pid answers from $SEQ_DUMPSYS ("-" for no answer) while the
# factory is registered, and never otherwise.
dumpsys() {
  [ "$1" = --pid ] && [ -n "${SEQ_DUMPSYS:-}" ] && [ -z "${NO_FACTORY:-}" ] || return 0
  lookup dumpsys
  d="$(pop "$SEQ_DUMPSYS")"; [ "$d" = - ] || echo "$d"
}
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
# Each walk over /proc for our library is timed in $LIBLOOKS, as it is what
# the watch must not repeat without need while the phone is awake.
rv4a_factory_with_lib() {
  [ -n "${LIBLOOKS:-}" ] && cat "$CLOCK" >> "$LIBLOOKS"
  grep -l "/$1\$" "$RV4A_PROC"/[0-9]*/maps 2>/dev/null |
    sed -n '1{s|/maps$||;s|.*/||;p;}'
}
# With $SEQ_DUMPSYS the real rv4a_factory_pid runs, fallback search included.
if [ -n "${SEQ_HOST:-}" ] && [ -z "${SEQ_DUMPSYS:-}" ]; then rv4a_factory_pid() { lookup factory; pop "$SEQ_HOST"; }; fi
# pidof of the factory's executable answers from $SEQ_PIDOF ("-" for none)
# when that is set.
pidof() {
  lookup "pidof $1"
  case "$1" in
    audioserver) pop "$SEQ_AS" ;;
    *) if [ -n "${SEQ_PIDOF:-}" ]; then d="$(pop "$SEQ_PIDOF")"; [ "$d" = - ] || echo "$d"; else pop "$SEQ_HOST"; fi ;;
  esac
}
cmd() { echo "notification: $*" >> "$NOTIFY"; }
# Never a real kill: the pids here are made up and may exist on the host.
# The process is gone from the fake /proc too, as it would be on a phone.
# With $UNREGISTER_ON_KILL the factory's service goes away with it, until an
# event brings it back.
kill() {
  echo "kill $*" >> "${KILLS:-/dev/null}"
  for a in "$@"; do pid="$a"; done
  [ -n "${RV4A_PROC:-}" ] && rm -rf "$RV4A_PROC/$pid"
  [ -n "${UNREGISTER_ON_KILL:-}" ] && NO_FACTORY=1
  return 0
}
mount() { echo "mount $*" >> "$MOUNTS"; }
umount() { echo "umount $*" >> "$UMOUNT"; }
