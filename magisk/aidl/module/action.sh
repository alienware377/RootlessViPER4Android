#!/system/bin/sh
# The manager's Action button, or by hand:
#   su -c sh /data/adb/modules/rv4a_engine_aidl/action.sh
# An on/off switch. Off sets our config copies aside and unmounts them; the
# audio HAL keeps our library until it restarts, so reboot. A second tap puts
# them back for the next boot, where the boot check runs first as always.
# Copies set aside by a safety stop are not touched: that needs a reinstall.

MODDIR="$(cd "$(dirname "$0")" 2>/dev/null && pwd)"
if [ -z "$MODDIR" ] || [ ! -f "$MODDIR/common/aidl_common.sh" ]; then
  echo "Could not find the module folder from $0."
  exit 0
fi
. "$MODDIR/common/aidl_common.sh"
echo "Status before: $(cat "$MODDIR/status" 2>/dev/null || echo unknown)"
echo

if rv4a_active "$MODDIR"; then
  {
    echo "$(date 2>/dev/null): switched off with the Action button"
    rv4a_hand_off "$MODDIR"
  } | tee -a "$MODDIR/boot.log"
  echo
  if rv4a_active "$MODDIR"; then
    echo "Could not switch it off (see above). Remove the module in the manager instead."
  else
    echo "Off. Reboot now to take the library out of the audio HAL."
    echo "Tap Action again to switch it back on."
  fi
elif rv4a_off_by_hand "$MODDIR"; then
  {
    echo "$(date 2>/dev/null): switched on again with the Action button"
    rv4a_hand_on "$MODDIR"
  } | tee -a "$MODDIR/boot.log"
  echo
  if rv4a_active "$MODDIR"; then
    echo "On again. Reboot to load it."
    if [ -f "$MODDIR/disable" ]; then
      echo "The module is also switched off in the manager. Switch it on"
      echo "there before you reboot, or nothing loads."
    fi
    echo "Tap Action again to switch it off."
  else
    echo "Could not switch it back on. Reinstall the module."
  fi
elif [ -d "$MODDIR/configs.disabled" ] || [ -f "$MODDIR/created_config.disabled" ]; then
  echo "Off after boots that did not complete. Switch the module on in"
  echo "the manager and reboot to try again. Action does not change it."
else
  echo "Off for safety (the status above says why), not with the Action"
  echo "button, so Action does not switch it back on. Reinstall the"
  echo "module to try again."
fi
echo
echo "Status now: $(cat "$MODDIR/status" 2>/dev/null || echo unknown)"
exit 0
