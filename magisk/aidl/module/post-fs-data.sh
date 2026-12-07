#!/system/bin/sh
# Boot watchdog and safety checks. Runs before the root manager mounts the
# module's files and normally before the audio HAL starts. Late/temporary
# root can invoke this after audio is running; the shared checks do not count
# that as an early boot, and service.sh handles checked live activation.
#
# Without our config mounts, the factory's next start reads files without
# our library. An already-loaded library stays until that process restarts;
# service.sh handles runtime rollback. Early safety actions set the copies
# aside before they can be mounted.
#
#  1. Put back copies the watchdog set aside after a bad boot.
#  2. Two boots in a row that did not complete: switch the module off.
#  3. Anything about the device changed since install (system update, a
#     different effect HAL version, a different stock config): set our copies
#     aside for good. They were made for a device that no longer exists.
#  4. Check our own copies before they are mounted.
#
# Then, on Magisk, mount them (KernelSU and APatch do that in post-mount.sh).

MODDIR=${0%/*}
[ -n "$MODDIR" ] && [ -d "$MODDIR" ] || exit 0
. "$MODDIR/common/aidl_common.sh"
rv4a_boot_check "$MODDIR"
rv4a_mount_stage "$MODDIR" post-fs-data
exit 0
