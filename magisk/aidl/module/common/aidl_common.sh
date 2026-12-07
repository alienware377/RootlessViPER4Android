#!/system/bin/sh
# Shared by customize.sh, the boot scripts and action.sh of the experimental
# AIDL module, and by the host-side tests in magisk/aidl/tests.
#
# Everything here reads the device through $RV4A_ROOT (empty on a device, a
# fixture tree in the tests), $RV4A_PROC and rv4a_getprop, so the same
# functions that run on a phone run against sample files on a PC.
#
# Written for POSIX sh with the toybox/busybox tools Magisk, KernelSU and
# APatch provide: sh, awk, sed, grep, tr, cmp, sha1sum or md5sum.

RV4A_ROOT="${RV4A_ROOT:-}"
RV4A_PROC="${RV4A_PROC:-/proc}"
RV4A_MODID="rv4a_engine_aidl"
RV4A_UUID="f27317f4-c984-4de6-9a90-545759495bf2"
RV4A_TYPE="f98765f4-c321-5de6-9a45-123459495ab2"
RV4A_LIBNAME="rv4a_aidl"
RV4A_SUPPORTED_VERSIONS="2 3 4"
RV4A_FACTORY="android.hardware.audio.effect.IFactory/default"
# Flag file that allows creating a config on phones that ship none (Pixel).
RV4A_CREATE_FLAG="/data/local/tmp/rv4a-aidl-pixel"
# What the boot scripts keep from logcat: our plugin, the factory and the
# framework side of the effect HAL, the linker and SELinux.
RV4A_LOG_PATTERN='RV4A|Root(less|ful)ViPER|rv4a_aidl|EffectHalAidl|EffectsFactoryHalAidl|EffectConfig|EffectFactory|AHAL_|TimeCheck|memfd|ashmem|Cannot do a user transaction|linker|dlopen|avc: +denied.*(audio|rv4a|soundfx)'

rv4a_getprop() {
  if [ -n "$RV4A_PROPS" ]; then
    sed -n "s/^$1=//p" "$RV4A_PROPS" | head -n 1
  else
    getprop "$1"
  fi
}

# ---------------------------------------------------------------------------
# What the effect HAL looks like from the outside
# ---------------------------------------------------------------------------

# "found" only for a registered service. `service check` prints
# "Service <name>: not found" otherwise, so the word alone is not enough.
rv4a_service_registered() {
  rv4a_timeout service check "$1" 2>/dev/null | grep -q ": found"
}

# Binder calls can block forever when the HAL hangs. Never let a diagnostic
# block the watchdog. Fixtures use shell functions instead of device commands.
rv4a_timeout() {
  if [ -n "$RV4A_PROPS" ]; then "$@"; else timeout -k 1 5 "$@"; fi
}

# aidl, hidl or none. The framework only uses the AIDL effect HAL when the
# factory is registered; otherwise it falls back to HIDL.
rv4a_hal_kind() {
  if rv4a_service_registered "$RV4A_FACTORY"; then echo aidl; return; fi
  if lshal 2>/dev/null | grep -q "IEffectsFactory"; then echo hidl; return; fi
  echo none
}

# The version the running factory reports for itself over binder: the
# interface version its code was generated from, which is what decides the
# layout of what it exchanges with a plugin. getInterfaceVersion is
# transaction 16777215 in every AIDL interface.
#
# The reply is usually printed as "Result: Parcel(00000000 00000002 '...')",
# but some builds put spaces inside the bracket (Android 17 on crDroid), and a
# longer reply is split over lines that each start with an offset such as
# "0x00000000:". Both are folded away before the two words are read.
rv4a_parcel_words() {
  tr '\n' ' ' | sed 's/0x[0-9a-fA-F]\{8\}://g' \
    | sed -n 's/.*Parcel([[:space:]]*\([0-9a-fA-F]\{8\}\)[[:space:]][[:space:]]*\([0-9a-fA-F]\{8\}\).*/\1 \2/p'
}

rv4a_binder_version() {
  out="$(rv4a_timeout service call "$RV4A_FACTORY" 16777215 2>/dev/null | rv4a_parcel_words)"
  st="${out% *}"
  hv="${out#* }"
  [ "$st" = 00000000 ] && [ -n "$hv" ] || return 0
  v="$(printf '%d' "0x$hv" 2>/dev/null)"
  case "$v" in ''|*[!0-9]*) return 0 ;; esac
  [ "$v" -ge 1 ] && [ "$v" -le 99 ] && echo "$v"
}

# getInterfaceVersion can still answer while the factory's work is stuck.
# In V2-V4, transaction 1 is queryEffects with three nullable UUID filters.
# Three absent parcelables request the existing descriptors, without creating
# an effect or changing playback. Check the exception status, not array layout.
rv4a_factory_responsive() {
  [ -n "$(rv4a_binder_version)" ] || return 1
  reply="$(rv4a_timeout service call "$RV4A_FACTORY" 1 i32 0 i32 0 i32 0 2>/dev/null | rv4a_parcel_words)"
  [ "${reply%% *}" = 00000000 ]
}

# ---------------------------------------------------------------------------
# VINTF: what the vendor declares. An AIDL entry without <version> means 1.
# ---------------------------------------------------------------------------
rv4a_vintf_files() {
  for f in "$RV4A_ROOT"/vendor/etc/vintf/manifest.xml \
           "$RV4A_ROOT"/vendor/etc/vintf/manifest_*.xml \
           "$RV4A_ROOT"/vendor/etc/vintf/manifest/*.xml \
           "$RV4A_ROOT"/odm/etc/vintf/manifest.xml \
           "$RV4A_ROOT"/odm/etc/vintf/manifest_*.xml \
           "$RV4A_ROOT"/odm/etc/vintf/manifest/*.xml \
           "$RV4A_ROOT"/vendor/manifest.xml \
           "$RV4A_ROOT"/odm/manifest.xml \
           "$RV4A_ROOT"/apex/*/etc/vintf/*.xml; do
    [ -f "$f" ] && echo "$f"
  done
}

# Prints "<version> <file>" for every AIDL declaration of the effect HAL.
rv4a_vintf_effect_entries() {
  rv4a_vintf_files | while read -r f; do
    awk -v file="$f" '
      { buf = buf " " $0 }
      END {
        # Comments first: a commented-out <hal> block is not a declaration.
        while ((i = index(buf, "<!--")) > 0) {
          rest = substr(buf, i + 4)
          j = index(rest, "-->")
          if (j == 0) { buf = substr(buf, 1, i - 1); break }
          buf = substr(buf, 1, i - 1) substr(rest, j + 3)
        }
        s = buf
        while ((i = index(s, "<hal")) > 0) {
          s = substr(s, i + 4)
          j = index(s, "</hal>")
          if (j == 0) break
          h = substr(s, 1, j - 1)
          s = substr(s, j + 6)
          if (h !~ /format="aidl"/) continue
          if (h !~ /<name>[ \t]*android\.hardware\.audio\.effect[ \t]*<\/name>/) continue
          v = 1
          if (match(h, /<version>[ \t]*[0-9]+/)) {
            t = substr(h, RSTART, RLENGTH)
            gsub(/[^0-9]/, "", t)
            v = t + 0
          }
          print v " " file
        }
      }' "$f"
  done
}

# Prints the version when every declaration agrees, nothing otherwise.
rv4a_vintf_effect_version() {
  rv4a_vintf_effect_entries | awk '{ print $1 }' | sort -u | awk '
    { n++; v = $1 } END { if (n == 1) print v }'
}

# ---------------------------------------------------------------------------
# The factory's process. It registers IFactory/default, and on Qualcomm,
# MediaTek and Pixel it is the same process as the core audio HAL, so if our
# library takes it down every sound on the device stops with it.
# ---------------------------------------------------------------------------
rv4a_factory_pid() {
  # Tests set this; "none" stands for a factory that could not be found.
  if [ -n "$RV4A_FACTORY_PID" ]; then
    [ "$RV4A_FACTORY_PID" = none ] || echo "$RV4A_FACTORY_PID"
    return
  fi
  p="$(rv4a_timeout dumpsys --pid "$RV4A_FACTORY" 2>/dev/null | tr -dc '0-9')"
  if [ -n "$p" ] && [ -d "$RV4A_PROC/$p" ]; then echo "$p"; return; fi
  # Older dumpsys without --pid: a process that maps an effect HAL interface
  # library. audioserver maps one too (it is the client), so it is skipped.
  for m in "$RV4A_PROC"/[0-9]*/maps; do
    d="${m%/maps}"
    case "$(readlink "$d/exe" 2>/dev/null)" in */audioserver) continue ;; esac
    if grep -q "android\.hardware\.audio\.effect-V[0-9]*-ndk" "$m" 2>/dev/null; then
      echo "${d##*/}"; return
    fi
  done
}

# Interface library versions mapped by a process, e.g. "3". Empty when the
# factory links its interface code statically.
rv4a_factory_ndk_versions() {
  grep -o "android\.hardware\.audio\.effect-V[0-9]*-ndk" "$RV4A_PROC/$1/maps" 2>/dev/null |
    sed 's/.*-V\([0-9]*\)-ndk/\1/' | sort -u | tr '\n' ' ' | sed 's/ $//'
}

rv4a_factory_exe() { readlink "$RV4A_PROC/$1/exe" 2>/dev/null; }

# Name of the APEX the factory runs from, if any.
rv4a_factory_apex() {
  exe="$(rv4a_factory_exe "$1")"
  case "$exe" in
    /apex/*) n="${exe#/apex/}"; n="${n%%/*}"; echo "${n%%@*}" ;;
  esac
}

# The factory's executable and the vendor libraries it has loaded that could
# hold its effect code: those are where the config file name is written.
rv4a_factory_binaries() {
  exe="$(rv4a_factory_exe "$1")"
  [ -n "$exe" ] && echo "$exe"
  awk '{ print $NF }' "$RV4A_PROC/$1/maps" 2>/dev/null | grep '\.so$' |
    grep -E '^/(vendor|odm|apex)/' | grep -iE 'audio|effect' | sort -u | head -n 40
  [ -f "$RV4A_ROOT/vendor/lib64/libeffectsconfig.so" ] && echo /vendor/lib64/libeffectsconfig.so
}

# Every audio effects config name or path written in those binaries, one per
# line, e.g. "audio_effects_config.xml" or "/vendor/etc/audio_effects_config.xml".
rv4a_factory_config_strings() {
  rv4a_factory_binaries "$1" | while read -r b; do
    [ -f "$RV4A_ROOT$b" ] || continue
    tr -c 'A-Za-z0-9_./-' '\n' < "$RV4A_ROOT$b" 2>/dev/null | grep -E 'audio_effects[A-Za-z0-9_]*\.xml$'
  done | sort -u
}

# ---------------------------------------------------------------------------
# Choosing the effect HAL version to build for.
#
# rv4a_choose_version <binder> <mapped versions> <manifest version>
# Prints "<version> <source>", "conflict <reason>" or "none". The factory's
# own answer over binder wins, then the interface library it has loaded, then
# the manifest: on Qualcomm the manifest has been seen to disagree with what
# the factory was built against, and the layout follows the build.
# ---------------------------------------------------------------------------
rv4a_choose_version() {
  b="$1"; m="$2"; v="$3"
  mc=0; for x in $m; do mc=$((mc + 1)); done
  if [ -n "$b" ]; then
    if [ "$mc" -ge 1 ]; then
      case " $m " in
        *" $b "*) ;;
        *) echo "conflict the factory answers V$b but has the V$m interface library loaded"; return ;;
      esac
    fi
    echo "$b binder"; return
  fi
  if [ "$mc" = 1 ]; then echo "$m mapped"; return; fi
  if [ "$mc" -gt 1 ]; then echo "conflict the factory has several interface versions loaded ($m)"; return; fi
  if [ -n "$v" ]; then echo "$v manifest"; return; fi
  echo none
}

# ---------------------------------------------------------------------------
# The config files.
#
# AOSP's factory reads the first of: its own APEX's etc/, /odm/etc,
# /vendor/etc/audio/sku_<ro.boot.product.vendor.sku>, /vendor/etc,
# /system/etc. Vendors move this around (Samsung adds _sec files, Qualcomm a
# _stub file in stub mode, Pixel builds the path into its own factory), so the
# module adds its lines to every copy the factory could plausibly read: a
# file the factory ignores is harmless, a missed one means no effect.
# ---------------------------------------------------------------------------

# Config file names this factory may read. Include both standard names even
# without binary strings: OEMs can keep a legacy copy alongside the AIDL one.
rv4a_config_names() {
  {
    echo audio_effects.xml
    echo audio_effects_config.xml
    rv4a_factory_config_strings "$1" | sed 's|.*/||' | grep -E '^audio_effects[A-Za-z0-9_]*\.xml$'
  } | sort -u | while read -r n; do
    case "$n" in
      *stub*) [ "$(rv4a_getprop vendor.audio.hal.stubmode)" = true ] && echo "$n" ;;
      *) echo "$n" ;;
    esac
  done
}

rv4a_config_dirs() {
  apex="$1"
  [ -n "$apex" ] && echo "/apex/$apex/etc"
  echo /odm/etc
  sku="$(rv4a_getprop ro.boot.product.vendor.sku)"
  [ -n "$sku" ] && echo "/vendor/etc/audio/sku_$sku"
  for d in "$RV4A_ROOT"/vendor/etc/audio/sku_*; do
    [ -d "$d" ] && echo "${d#$RV4A_ROOT}"
  done
  echo /vendor/etc/audio
  echo /vendor/etc
  echo /system/etc
}

# A device path with its symlinks resolved (/odm/etc/x -> /vendor/odm/etc/x
# where /odm links into /vendor), so one file always has one name.
rv4a_real_path() {
  rp="$(readlink -f "$RV4A_ROOT$1" 2>/dev/null)"; rp="${rp#$RV4A_ROOT}"
  echo "${rp:-$1}"
}

# The one file AOSP's order says the factory reads, by its real path, as
# rv4a_candidate_configs lists it. Empty when there is none.
rv4a_primary_config() {
  apex="$1"
  if [ -n "$apex" ] && [ -f "$RV4A_ROOT/apex/$apex/etc/audio_effects_config.xml" ]; then
    rv4a_real_path "/apex/$apex/etc/audio_effects_config.xml"; return
  fi
  sku="$(rv4a_getprop ro.boot.product.vendor.sku)"
  for d in /odm/etc ${sku:+/vendor/etc/audio/sku_$sku} /vendor/etc /system/etc; do
    if [ -r "$RV4A_ROOT$d/audio_effects_config.xml" ]; then
      rv4a_real_path "$d/audio_effects_config.xml"; return
    fi
  done
}

# Every existing config the factory may read, one path per line, each file
# once even when it is reachable through a symlink (/odm -> /vendor/odm).
rv4a_candidate_configs() {
  apex="$1"; names="$2"
  rv4a_config_dirs "$apex" | while read -r d; do
    for n in $names; do
      f="$d/$n"
      [ -f "$RV4A_ROOT$f" ] || continue
      rv4a_real_path "$f"
    done
  done | awk '!seen[$0]++'
}

# Where the factory looks when the phone ships no config at all: the path
# written into the factory itself (Pixel), as long as it does not exist.
rv4a_builtin_config_path() {
  rv4a_factory_config_strings "$1" | grep -E '^/vendor/etc/audio_effects_config\.xml$' | head -n 1
}

# ---------------------------------------------------------------------------
# Patching. Two whole lines are added, one before </libraries> and one before
# </effects>, each with the line ending its neighbour uses. Every other byte
# is kept. A file whose closing tags do not sit on lines of their own is
# refused rather than rewritten.
# ---------------------------------------------------------------------------
rv4a_lib_line() { echo "<library name=\"$RV4A_LIBNAME\" path=\"$1\"/>"; }
rv4a_effect_line() {
  echo "<effect name=\"$RV4A_LIBNAME\" library=\"$RV4A_LIBNAME\" uuid=\"$RV4A_UUID\" type=\"$RV4A_TYPE\"/>"
}

# The file with our lines removed. Our lines are identified by our library
# name only, so nothing that belongs to the device can ever match.
rv4a_strip() {
  awk '
    index($0, "<library name=\"rv4a_aidl\"") { next }
    index($0, "library=\"rv4a_aidl\"") { next }
    { print }' "$1"
}

# A fingerprint of a config with our lines removed, so the same device file
# gives the same answer whether or not our copy is mounted over it.
rv4a_config_sig() {
  if command -v sha1sum >/dev/null 2>&1; then
    rv4a_strip "$1" | sha1sum | awk '{ print $1 }'
  else
    rv4a_strip "$1" | md5sum | awk '{ print $1 }'
  fi
}

# rv4a_patch <original> <output> <library file name>
# Returns 0 on success, 3 when the file's layout is not one we patch.
rv4a_patch() {
  rv4a_strip "$1" | awk -v lib="$(rv4a_lib_line "$3")" -v eff="$(rv4a_effect_line)" '
    {
      line = $0
      cr = ""
      core = line
      if (substr(line, length(line), 1) == "\r") { cr = "\r"; core = substr(line, 1, length(line) - 1) }
      if (!incomment && !donelib && core ~ /^[ \t]*<\/libraries>[ \t]*$/) {
        ind = core; sub(/<.*/, "", ind)
        print ind "    " lib cr
        donelib = 1
      }
      if (!incomment && !doneeff && core ~ /^[ \t]*<\/effects>[ \t]*$/) {
        ind = core; sub(/<.*/, "", ind)
        print ind "    " eff cr
        doneeff = 1
      }
      print line
      # Track comments so a closing tag inside one is never used.
      s = core
      while (1) {
        if (incomment) { k = index(s, "-->"); if (!k) break; incomment = 0; s = substr(s, k + 3) }
        else { k = index(s, "<!--"); if (!k) break; incomment = 1; s = substr(s, k + 4) }
      }
    }
    END { if (!donelib || !doneeff) exit 3 }' > "$2"
}

# A whole config for a phone that ships none: only our library and effect.
rv4a_minimal_config() {
  cat <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<audio_effects_conf version="2.0" xmlns="http://schemas.android.com/audio/audio_effects_conf/v2_0">
    <libraries>
        $(rv4a_lib_line "$1")
    </libraries>
    <effects>
        $(rv4a_effect_line)
    </effects>
</audio_effects_conf>
EOF
}

# rv4a_validate <original> <patched> <library file name>
# Prints the first problem found and returns 1, or returns 0.
rv4a_validate() {
  orig="$1"; out="$2"; lib="$3"
  [ -s "$out" ] || { echo "patched config is empty"; return 1; }
  # Everything that was there is still there, unchanged and in order.
  t1="$out.orig.$$"; t2="$out.strip.$$"
  rv4a_strip "$orig" > "$t1"; rv4a_strip "$out" > "$t2"
  if ! cmp -s "$t1" "$t2"; then rm -f "$t1" "$t2"; echo "the original content was altered"; return 1; fi
  rm -f "$t1" "$t2"
  n="$(grep -c "<library name=\"$RV4A_LIBNAME\" path=\"$lib\"/>" "$out")"
  [ "$n" = 1 ] || { echo "library line present $n times"; return 1; }
  n="$(grep -c "uuid=\"$RV4A_UUID\"" "$out")"
  [ "$n" = 1 ] || { echo "our uuid present $n times"; return 1; }
  # Our lines sit inside the sections they belong to. Text inside comments
  # is ignored, as the factory's XML parser ignores it.
  awk -v lib="<library name=\"$RV4A_LIBNAME\"" -v eff="library=\"$RV4A_LIBNAME\"" '
    function visible(line,   out, k) {
      out = ""
      while (1) {
        if (incomment) { k = index(line, "-->"); if (!k) return out; incomment = 0; line = substr(line, k + 3) }
        else { k = index(line, "<!--"); if (!k) return out line; out = out substr(line, 1, k - 1); incomment = 1; line = substr(line, k + 4) }
      }
    }
    {
      v = visible($0)
      if (index(v, "<libraries>") && !lo) lo = NR
      if (index(v, "</libraries>") && !lc) lc = NR
      if (index(v, "<effects>") && !eo) eo = NR
      if (index(v, "</effects>") && !ec) ec = NR
      if (index(v, lib)) ll = NR
      if (index(v, eff)) el = NR
      if (index(v, "</audio_effects_conf>")) root = 1
    }
    END { exit !(lo && lo < ll && ll < lc && eo && eo < el && el < ec && root) }' "$out" ||
    { echo "our lines are not inside <libraries> and <effects>"; return 1; }
  return 0
}

# ---------------------------------------------------------------------------
# Other modules
# ---------------------------------------------------------------------------

# Modules that answer to the same effect uuid, or replace the factory.
rv4a_conflicting_modules() {
  for m in ainur_jamesdsp jamesdsp ainur_lightningdsp lightningdsp rv4a_engine \
           sv_apixaml pixaml PIXAML ViPER4AndroidFX viperfx_re ViPERFX_RE; do
    d="$RV4A_ROOT/data/adb/modules/$m"
    [ -d "$d" ] || continue
    [ -f "$d/remove" ] && continue
    if [ -f "$d/disable" ]; then echo "$m(disabled)"; else echo "$m"; fi
  done
}

rv4a_aml_present() {
  for m in aml AML ainur_aml; do
    d="$RV4A_ROOT/data/adb/modules/$m"
    [ -d "$d" ] && [ ! -f "$d/remove" ] && [ ! -f "$d/disable" ] && return 0
  done
  return 1
}

# Active modules that ship their own copy of a path (any layout a manager
# mounts: system/vendor/..., or vendor/... and odm/... at the top).
rv4a_modules_with_file() {
  for d in "$RV4A_ROOT"/data/adb/modules/*/; do
    d="${d%/}"; id="${d##*/}"
    [ "$id" = "$RV4A_MODID" ] && continue
    [ -f "$d/disable" ] || [ -f "$d/remove" ] && continue
    for c in "$d/system$1" "$d$1"; do
      if [ -e "$c" ]; then echo "$id"; break; fi
    done
  done
}

# Active modules that add files next to a path. On Magisk that puts a fresh
# directory over its folder after our own mounts, which would hide our copy.
rv4a_modules_in_dir() {
  dir="${1%/*}"
  for d in "$RV4A_ROOT"/data/adb/modules/*/; do
    d="${d%/}"; id="${d##*/}"
    [ "$id" = "$RV4A_MODID" ] && continue
    [ -f "$d/disable" ] || [ -f "$d/remove" ] && continue
    for c in "$d/system$dir" "$d$dir"; do
      if [ -d "$c" ] && [ -n "$(ls -A "$c" 2>/dev/null)" ]; then echo "$id"; break; fi
    done
  done
}

# Something other than this module mounted over a path, seen from init.
rv4a_foreign_mount() {
  awk -v p="$1" -v me="$RV4A_MODID" '$5 == p && !index($4, me) { print $4; exit }' \
    "$RV4A_PROC/1/mountinfo" 2>/dev/null
}

# ---------------------------------------------------------------------------
# The root manager
# ---------------------------------------------------------------------------
# The variables KernelSU and APatch set come first, because a folder can be
# left behind by a manager that was replaced. Magisk sets no variable in boot
# scripts, so its own folder has to speak for it before the other two count.
rv4a_root_impl() {
  if [ -n "$KSU" ] && [ "$KSU" != false ]; then echo KernelSU
  elif [ -n "$APATCH" ] && [ "$APATCH" != false ]; then echo APatch
  elif [ -n "$MAGISK_VER_CODE" ] || [ -d "$RV4A_ROOT/data/adb/magisk" ]; then echo Magisk
  elif [ -d "$RV4A_ROOT/data/adb/ksu" ]; then echo KernelSU
  elif [ -d "$RV4A_ROOT/data/adb/ap" ]; then echo APatch
  else echo unknown; fi
}

# The major version of KernelSU's userspace, 0 when unknown.
rv4a_ksu_major() {
  v="$KSU_VER"
  [ -n "$v" ] || v="$(ksud -V 2>/dev/null)"
  v="$(echo "$v" | sed -n 's/[^0-9]*\([0-9][0-9]*\)\..*/\1/p' | head -n 1)"
  echo "${v:-0}"
}

# Root that is loaded after boot (KernelSU late-load, temporary root
# exploits): no post-fs-data stage, so the audio HAL has read its config
# before this module could show it anything.
rv4a_late_load() {
  [ "$KSU_LATE_LOAD" = 1 ] || [ "$KSU_RUNTIME_MODE" = late-load ] ||
    [ "$(rv4a_getprop sys.boot_completed)" = 1 ] ||
    rv4a_service_registered "$RV4A_FACTORY"
}

rv4a_metamodule() {
  [ -e "$RV4A_ROOT/data/adb/metamodule" ] || [ -L "$RV4A_ROOT/data/adb/metamodule" ]
}

# install.prop: what the install was based on, read back on every boot.
rv4a_prop() { sed -n "s/^$1=//p" "$2" 2>/dev/null | head -n 1; }

# The configs this install patched, one path per line.
rv4a_installed_configs() {
  n="$(rv4a_prop configs "$1")"
  case "$n" in ''|*[!0-9]*) return 0 ;; esac
  i=1
  while [ $i -le "$n" ]; do rv4a_prop "config_$i" "$1"; i=$((i + 1)); done
}

# ---------------------------------------------------------------------------
# Mounts. Our config copies are bind mounted over the device's files by this
# module itself rather than by the root manager, so they can be taken away at
# any time, on every manager: KernelSU's overlay of a whole partition cannot
# be undone without a reboot, a single bind mount can. They are made in
# init's mount namespace, which the audio HAL runs in.
# ---------------------------------------------------------------------------
rv4a_in_init() {
  # The tests (RV4A_PROPS set) stub mount and umount and need no namespace.
  if [ -n "$RV4A_PROPS" ] || [ "$(readlink /proc/self/ns/mnt)" = "$(readlink /proc/1/ns/mnt)" ]; then
    "$@"
  elif command -v nsenter >/dev/null 2>&1; then
    nsenter -t 1 -m "$@"
  else
    echo "cannot enter init's mount namespace: nsenter is unavailable" >&2
    return 1
  fi
}

# Is our copy mounted at this path, seen from init?
rv4a_our_mount() {
  awk -v p="$1" -v me="$RV4A_MODID" '$5 == p && index($4, me) { f = 1 } END { exit !f }' \
    "$RV4A_PROC/1/mountinfo" 2>/dev/null
}

# The SELinux label a copy should carry: the original's, so the factory may
# read it exactly as it reads the original.
rv4a_label_of() {
  l="$(ls -Zd "$RV4A_ROOT$1" 2>/dev/null | awk '{ for (i = 1; i <= NF; i++) if ($i ~ /^u:object_r:/) { print $i; exit } }')"
  echo "${l:-u:object_r:vendor_configs_file:s0}"
}

# rv4a_mount_configs <moddir>: mounts every config copy this install has.
# Prints what it did. On failure, roll back the whole selected set, including
# copies mounted by an earlier stage. A partial set must never activate audio.
rv4a_mount_configs() (
  configs="$(rv4a_installed_configs "$1/install.prop")"
  primary="$(rv4a_prop primary "$1/install.prop")"
  primary_found=no; mounted=""; failure=""
  for c in $configs; do
    [ "$c" != "$primary" ] || primary_found=yes
    rv4a_our_mount "$c" && mounted="$c $mounted"
  done
  if [ "$primary_found" != yes ]; then
    failure="primary config ${primary:-missing} is not selected"
  fi
  for c in $configs; do
    [ -z "$failure" ] || break
    src="$1/configs$c"
    if [ ! -f "$src" ]; then
      failure="config copy missing: $c"; break
    fi
    if rv4a_our_mount "$c"; then echo "already mounted: $c"; continue; fi
    lbl="$(rv4a_prop "label_$(rv4a_config_index "$1" "$c")" "$1/install.prop")"
    chcon "${lbl:-u:object_r:vendor_configs_file:s0}" "$src" 2>/dev/null
    chmod 0644 "$src" 2>/dev/null
    if rv4a_in_init mount -o bind "$src" "$RV4A_ROOT$c" 2>/dev/null; then
      echo "mounted our copy over $c"
      mounted="$c $mounted"
    else
      failure="could not mount our copy over $c"; break
    fi
  done
  [ -n "$failure" ] || return 0
  echo "$failure; rolling back config mounts, leaving audio alone"
  rollback_failed=no
  for c in $mounted; do
    if rv4a_in_init umount -l "$RV4A_ROOT$c" 2>/dev/null; then
      echo "unmounted our copy of $c"
    else
      echo "could not unmount our copy of $c; reboot is required"
      rollback_failed=yes
    fi
  done
  [ "$rollback_failed" = no ] || failure="$failure; rollback incomplete, reboot required"
  rv4a_set_status "$1" "inactive: $failure"
  return 1
)

rv4a_config_index() {
  n="$(rv4a_prop configs "$1/install.prop")"
  case "$n" in ''|*[!0-9]*) return 0 ;; esac
  i=1
  while [ $i -le "$n" ]; do
    [ "$(rv4a_prop "config_$i" "$1/install.prop")" = "$2" ] && { echo $i; return; }
    i=$((i + 1))
  done
}

# Takes away every mount of ours, so the next time the audio HAL starts it
# reads the stock files.
rv4a_unmount_configs() {
  unmount_rc=0
  for c in $(rv4a_installed_configs "$1/install.prop"); do
    if rv4a_our_mount "$c"; then
      if rv4a_in_init umount -l "$RV4A_ROOT$c" 2>/dev/null; then
        echo "unmounted our copy of $c"
      else
        echo "could not unmount our copy of $c"; unmount_rc=1
      fi
    fi
  done
  return "$unmount_rc"
}

# Resolve existing ancestors, including partition/lib64/soundfx symlinks.
# The destination itself need not exist. Never write to the device tree.
rv4a_module_path() (
  path="$1"; tail=""
  while [ ! -e "$RV4A_ROOT$path" ] && [ ! -L "$RV4A_ROOT$path" ] && [ "$path" != / ]; do
    tail="/${path##*/}$tail"; path="${path%/*}"; path="${path:-/}"
  done
  resolved="$(readlink -f "$RV4A_ROOT$path" 2>/dev/null)" || exit 1
  [ -n "$resolved" ] || exit 1
  path="${resolved#$RV4A_ROOT}$tail"
  case "$path" in
    /system/*) echo "${path#/}" ;;
    /vendor/*|/odm/*|/product/*|/system_ext/*|/oem/*)
      case "$(rv4a_root_impl)" in
        Magisk) echo "system$path" ;;
        *) echo "${path#/}" ;;
      esac ;;
    *) return 1 ;;
  esac
)

# Also accept old installs and managers that relocate system/vendor.
rv4a_library_source() (
  lib="$(rv4a_prop lib "$1/install.prop")"
  rel="$(rv4a_prop lib_module_path "$1/install.prop")"
  case "$rel" in
    ''|/*|*../*) ;;
    *)
      [ ! -f "$1/$rel" ] || { echo "$1/$rel"; exit 0; }
      case "$rel" in
        system/vendor/*|system/odm/*|system/product/*|system/system_ext/*|system/oem/*)
          [ ! -f "$1/${rel#system/}" ] || { echo "$1/${rel#system/}"; exit 0; } ;;
      esac ;;
  esac
  for rel in "vendor/lib64/soundfx/$lib" "system/vendor/lib64/soundfx/$lib"; do
    [ ! -f "$1/$rel" ] || { echo "$1/$rel"; exit 0; }
  done
  exit 1
)

rv4a_created_config() {
  rel="$(rv4a_prop created_module_path "$1/install.prop")"
  echo "$1/${rel:-system/vendor/etc/audio_effects_config.xml}"
}

# Check the AOSP search roots in init's mount namespace, not system/vendor.
rv4a_lib_visible() {
  lib="$(rv4a_prop lib "$1/install.prop")"
  source="$(rv4a_library_source "$1")" || return 1
  [ -n "$lib" ] || return 1
  for dir in /odm/lib64/soundfx /vendor/lib64/soundfx /system/lib64/soundfx; do
    if rv4a_in_init test -e "$RV4A_ROOT$dir/$lib"; then
      rv4a_in_init cmp -s "$RV4A_ROOT$dir/$lib" "$source"
      return $?
    fi
  done
  return 1
}

# ---------------------------------------------------------------------------
# Status, quarantine and notices
# ---------------------------------------------------------------------------
RV4A_DESC="Experimental: the RootfulViPER4Android engine for phones with the AIDL audio effect HAL."

# Shown in the root manager's module list, so whoever installed it can see
# what the module last decided without reading any log.
rv4a_set_status() {
  [ "$(cat "$1/status" 2>/dev/null)" != "$2" ] || return 0
  echo "$2" > "$1/status"
  if [ -f "$1/module.prop" ]; then
    sed -i "s|^description=.*|description=$RV4A_DESC Status: $2|" "$1/module.prop" 2>/dev/null
  fi
}

# Is there a config copy that would be used on this boot?
rv4a_active() {
  [ -d "$1/configs" ] || [ -f "$(rv4a_created_config "$1")" ]
}

# Sets our config copies aside for good. Without them the factory reads only
# the device's own files and never loads our library. Set-aside copies are
# never put back automatically; reinstalling makes fresh ones.
rv4a_quarantine() {
  if [ -d "$1/configs" ]; then
    rm -rf "$1/configs.rejected"
    mv -f "$1/configs" "$1/configs.rejected" && echo "set our config copies aside: $2"
  fi
  if [ -f "$(rv4a_created_config "$1")" ]; then
    mv -f "$(rv4a_created_config "$1")" "$1/created_config.rejected" &&
      echo "set the created config aside: $2"
    # A metamodule mounts its own copy of this file, so the rename above does
    # not reach it. skip_mount does, from the next boot; a reinstall clears it.
    touch "$1/skip_mount"
  fi
  rv4a_set_status "$1" "switched off ($2). Reinstall to try again."
}

rv4a_notify() {
  title="RV4A AIDL engine"
  rv4a_timeout cmd notification post -S bigtext -t "$title" rv4a_aidl "$1" >/dev/null 2>&1 ||
    rv4a_timeout su 2000 -c "cmd notification post -S bigtext -t '$title' rv4a_aidl '$1'" >/dev/null 2>&1 ||
    echo "could not post a notification"
}

# A filtered copy of logcat in the module folder. The factory's start-up
# lines rotate out of the log buffer quickly, so the boot script keeps them.
rv4a_save_logcat() {
  {
    echo "--- $2 $(date 2>/dev/null)"
    rv4a_timeout logcat -b all -d 2>/dev/null | grep -E "$RV4A_LOG_PATTERN" | tail -n 1500
  } > "$1/logcat.$3.txt" 2>/dev/null
}

# ---------------------------------------------------------------------------
# post-fs-data: watchdog and drift checks. Prints its log to stdout. Runs
# before the root manager mounts anything and before the audio HAL starts.
# ---------------------------------------------------------------------------
rv4a_boot_check_body() {
  MODDIR="$1"
  P="$MODDIR/install.prop"
  MARK="$MODDIR/.boot_incomplete"
  STRIKES="$MODDIR/.boot_strikes"
  echo "--- boot check $(date 2>/dev/null) ---"
  if [ ! -f "$P" ]; then
    echo "no install.prop; nothing to check"
    return 0
  fi
  LIB="$(rv4a_prop lib "$P")"
  VER="$(rv4a_prop hal_version "$P")"

  # 1. Copies the watchdog set aside come back once a boot is attempted
  #    again, so re-enabling the module works on this boot.
  if [ -d "$MODDIR/configs.disabled" ] && [ ! -d "$MODDIR/configs" ]; then
    mv "$MODDIR/configs.disabled" "$MODDIR/configs" && echo "restored our configs after a watchdog stop"
  fi
  if [ -f "$MODDIR/created_config.disabled" ]; then
    mkdir -p "$(dirname "$(rv4a_created_config "$MODDIR")")"
    mv "$MODDIR/created_config.disabled" "$(rv4a_created_config "$MODDIR")" &&
      echo "restored the created config after a watchdog stop"
  fi

  if ! rv4a_active "$MODDIR"; then
    rm -f "$MARK" "$STRIKES" "$MODDIR/.early_boot"
    echo "no config copy is active ($(cat "$MODDIR/status" 2>/dev/null)); the device runs stock"
    return 0
  fi

  # 2. Two strikes, as in the legacy module: one unfinished boot can be a
  #    power cut or a long first boot after an update.
  # Only an early, known-manager boot is evidence for the boot watchdog.
  # A root session ending is not evidence that Android failed to boot. Scope
  # the marker to the kernel boot ID so repeated hooks cannot add strikes.
  boot_id="$(cat "$RV4A_PROC/sys/kernel/random/boot_id" 2>/dev/null)"
  early_boot=yes
  if rv4a_late_load || [ "$(rv4a_root_impl)" = unknown ]; then
    early_boot=no
  fi
  if [ "$early_boot" = no ]; then
    rm -f "$MARK" "$STRIKES" "$MODDIR/.early_boot"
  elif [ -f "$MARK" ] && [ -n "$boot_id" ] && [ "$(cat "$MARK")" != "$boot_id" ]; then
    n="$(cat "$STRIKES" 2>/dev/null)"
    case "$n" in ''|*[!0-9]*) n=0 ;; esac
    n=$((n + 1))
    echo "$n" > "$STRIKES"
    echo "previous boot did not complete (strike $n)"
    if [ "$n" -ge 2 ]; then
      touch "$MODDIR/disable" || echo "WARNING: could not create the disable flag"
      [ -d "$MODDIR/configs" ] && mv "$MODDIR/configs" "$MODDIR/configs.disabled" && echo "set our configs aside (watchdog)"
      [ -f "$(rv4a_created_config "$MODDIR")" ] &&
        mv -f "$(rv4a_created_config "$MODDIR")" "$MODDIR/created_config.disabled" &&
        echo "set the created config aside (watchdog)"
      rm -f "$MARK" "$STRIKES"
      rv4a_set_status "$MODDIR" "switched off after $n boots that did not complete. Re-enable it to try again"
      echo "module disabled"
      return 0
    fi
  elif [ ! -f "$MARK" ]; then
    rm -f "$STRIKES"
  fi
  if [ "$early_boot" = yes ] && [ -n "$boot_id" ]; then
    echo "$boot_id" > "$MARK" || echo "WARNING: could not write the boot marker; watchdog is off"
    echo "$boot_id" > "$MODDIR/.early_boot"
  fi

  # 3. Is this still the device we were installed on?
  fp="$(rv4a_getprop ro.vendor.build.fingerprint)"
  ofp="$(rv4a_prop vendor_fingerprint "$P")"
  if [ -n "$ofp" ] && [ -n "$fp" ] && [ "$fp" != "$ofp" ]; then
    echo "vendor build changed: $ofp -> $fp"
    rv4a_quarantine "$MODDIR" "the system was updated"
    return 0
  fi
  now="$(rv4a_vintf_effect_version)"
  was="$(rv4a_prop vintf_version "$P")"
  if [ -n "$now" ] && [ -n "$was" ] && [ "$now" != "$was" ]; then
    echo "declared effect HAL version changed: V$was -> V$now"
    rv4a_quarantine "$MODDIR" "the effect HAL is now V$now, this install is V$VER"
    return 0
  fi
  i=1
  for c in $(rv4a_installed_configs "$P"); do
    if [ "$(rv4a_prop create "$P")" = 1 ]; then
      # Some managers mount module files before this runs, so a file that
      # carries our uuid is our own.
      if [ -e "$RV4A_ROOT$c" ] && ! grep -q "$RV4A_UUID" "$RV4A_ROOT$c" 2>/dev/null; then
        echo "$c exists now, this install created one"
        rv4a_quarantine "$MODDIR" "the phone now has its own $c"
        return 0
      fi
      continue
    fi
    if [ ! -r "$RV4A_ROOT$c" ]; then
      echo "$c is gone"
      rv4a_quarantine "$MODDIR" "the stock config $c is gone"
      return 0
    fi
    if [ "$(rv4a_config_sig "$RV4A_ROOT$c")" != "$(rv4a_prop "sig_$i" "$P")" ]; then
      echo "$c differs from the one this install was made from"
      rv4a_quarantine "$MODDIR" "the stock config changed"
      return 0
    fi
    i=$((i + 1))
  done

  # 4. Our copies: the stock file plus our two lines, nothing else, and the
  #    library they name is the one for this version.
  if [ "$LIB" != "librv4a_aidl_v$VER.so" ] ||
     ! LIB_SOURCE="$(rv4a_library_source "$MODDIR")"; then
    echo "library $LIB missing or not for V$VER"
    rv4a_quarantine "$MODDIR" "the library is missing"
    return 0
  fi
  chcon u:object_r:vendor_file:s0 "$LIB_SOURCE" 2>/dev/null
  for c in $(rv4a_installed_configs "$P"); do
    [ "$(rv4a_prop create "$P")" = 1 ] && continue
    if ! why="$(rv4a_validate "$RV4A_ROOT$c" "$MODDIR/configs$c" "$LIB")"; then
      echo "our copy of $c failed validation: $why"
      rv4a_quarantine "$MODDIR" "a config copy failed a check"
      return 0
    fi
  done
  echo "ok: V$VER, $LIB, configs: $(rv4a_installed_configs "$P" | tr '\n' ' ')"
  rv4a_set_status "$MODDIR" "installed for effect HAL V$VER, checking this boot"
  return 0
}

rv4a_boot_check() {
  [ -f "$1/boot.log" ] && mv -f "$1/boot.log" "$1/boot.log.1"
  rv4a_boot_check_body "$1" > "$1/boot.log" 2>&1
}

# Mounting, after the boot check. $2 says which stage is calling: on
# KernelSU and APatch the manager mounts the module's own files between
# post-fs-data and post-mount, and a mount made before that would end up
# underneath its overlay, so ours are made in post-mount there. Magisk has
# no post-mount stage and does not touch the files we mount.
rv4a_mount_stage() {
  MODDIR="$1"
  P="$MODDIR/install.prop"
  [ -d "$MODDIR/configs" ] && [ -f "$P" ] || return 0
  case "$(rv4a_root_impl):$2" in
    Magisk:post-fs-data|KernelSU:post-mount|APatch:post-mount|*:service) ;;
    *) return 0 ;;
  esac
  {
    if { [ "$2" != post-fs-data ] || rv4a_late_load; } && ! rv4a_lib_visible "$MODDIR"; then
      echo "$(rv4a_prop lib "$P") is not in the factory's /odm, /vendor or /system lib64/soundfx search paths: the root manager did not mount this module's files. Our configs stay unmounted, the phone runs stock."
      rv4a_set_status "$MODDIR" "inactive: the root manager did not mount the library (KernelSU 3 and later need a metamodule such as meta-overlayfs)"
      return 1
    fi
    # Another module's copy mounted since post-fs-data would be what we read
    # here; our copy was made from the stock file, so do not cover theirs.
    i=1
    for c in $(rv4a_installed_configs "$P"); do
      if ! rv4a_our_mount "$c" && [ "$(rv4a_config_sig "$RV4A_ROOT$c")" != "$(rv4a_prop "sig_$i" "$P")" ]; then
        echo "$c is no longer the stock file at mount time (another module?); not mounting"
        rv4a_set_status "$MODDIR" "inactive: $c was replaced by something else at boot"
        return 1
      fi
      i=$((i + 1))
    done
    rv4a_mount_configs "$MODDIR"
  } >> "$MODDIR/boot.log" 2>&1
}

# ---------------------------------------------------------------------------
# service.sh: watching the audio HAL. Starts as soon as the late_start stage
# runs, which is before boot completes and usually after the HAL started, so
# a crash loop that keeps Android from finishing its boot is caught too.
# ---------------------------------------------------------------------------
rv4a_log() { echo "$(date 2>/dev/null): $*" >> "$MODDIR/boot.log" 2>/dev/null; }
rv4a_now() {
  if [ -r "$RV4A_PROC/uptime" ]; then awk '{ print int($1) }' "$RV4A_PROC/uptime"
  else date +%s; fi
}

rv4a_root_session_alive() {
  [ -n "$RV4A_PROPS" ] || {
    [ "$(id -u)" = 0 ] && readlink "$RV4A_PROC/1/ns/mnt" >/dev/null 2>&1
  }
}

# Our library has made the audio HAL unusable: set our configs aside, take
# our mounts away so the HAL's next start reads the stock files, and post a
# notification.
rv4a_give_up() {
  rv4a_log "$1"
  rv4a_quarantine "$MODDIR" "$2" >> "$MODDIR/boot.log" 2>&1
  stock_ready=yes
  rv4a_unmount_configs "$MODDIR" >> "$MODDIR/boot.log" 2>&1 || stock_ready=no
  # A config created by a metamodule has no underlying stock file to reveal.
  # Cover its still-mounted copy with the same config minus our entries.
  if [ "$(rv4a_prop create "$P")" = 1 ]; then
    c="$(rv4a_prop primary "$P")"
    if [ -f "$MODDIR/created_config.rejected" ]; then
      if rv4a_strip "$MODDIR/created_config.rejected" > "$MODDIR/stock_config.xml" &&
         chmod 0644 "$MODDIR/stock_config.xml" &&
         chcon u:object_r:vendor_configs_file:s0 "$MODDIR/stock_config.xml" 2>/dev/null &&
         grep -q '</audio_effects_conf>' "$MODDIR/stock_config.xml" &&
         rv4a_in_init mount -o bind "$MODDIR/stock_config.xml" "$RV4A_ROOT$c"; then
        rv4a_log "covered the created config with a plugin-free copy"
      else
        stock_ready=no
        rv4a_log "WARNING: could not hide the created config; reboot is required"
      fi
    else
      stock_ready=no
      rv4a_log "WARNING: the created config could not be set aside; reboot is required"
    fi
  fi
  # A hung process will not restart itself just because its config changed.
  # Ask init once, only after removing our entries. Never signal an arbitrary
  # PID or repeatedly restart a broken service.
  if [ "$stock_ready" = yes ] && [ -n "$FACTORY_SERVICE" ]; then
    rv4a_restart_factory && rv4a_wait_factory || rv4a_log "stock audio recovery failed; reboot is required"
  fi
  rv4a_save_logcat "$MODDIR" "after giving up: $1" giveup
  rv4a_notify "The AIDL engine switched itself off: $2. Sound should come back by itself; reboot if it does not. Then run rv4a-aidl-diag.sh from the module folder and send the file it writes." >> "$MODDIR/boot.log" 2>&1
}

rv4a_pid_of_exe() { [ -n "$1" ] && pidof "$(basename "$1")" 2>/dev/null | awk '{ print $1 }'; }

# rv4a_restart_window <now> <timestamps>: how many are within 180 s.
rv4a_restart_window() {
  n=0
  for t in $2; do [ $(($1 - t)) -le 180 ] && n=$((n + 1)); done
  echo $n
}

rv4a_service_check() {
  MODDIR="$1"
  rv4a_root_session_alive || return 0
  [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ] || return 0
  # A temporary root may only invoke service.sh. Run the same validation, but
  # do not reinterpret a normal early-boot check as a late root session.
  NEEDS_ACTIVATION=no
  id="$(cat "$RV4A_PROC/sys/kernel/random/boot_id" 2>/dev/null)"
  if [ -z "$id" ] || [ "$(cat "$MODDIR/.early_boot" 2>/dev/null)" != "$id" ]; then
    NEEDS_ACTIVATION=yes
    rv4a_boot_check "$MODDIR"
  fi
  P="$MODDIR/install.prop"
  LIB="$(rv4a_prop lib "$P")"
  VER="$(rv4a_prop hal_version "$P")"
  STEP="${RV4A_STEP:-3}"
  exe="$(rv4a_prop factory_exe "$P")"
  FACTORY_SERVICE=""
  if ! rv4a_service_registered "$RV4A_FACTORY"; then
    host="$(rv4a_pid_of_exe "$exe")"
    FACTORY_SERVICE="$(rv4a_init_service "$host")"
  fi

  [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ] || return 0
  # Managers that have no post-mount hook get the same checked mount path.
  # Never expose a config naming a library which the HAL cannot open.
  for c in $(rv4a_installed_configs "$P"); do
    rv4a_our_mount "$c" || NEEDS_ACTIVATION=yes
  done
  if ! rv4a_mount_stage "$MODDIR" service; then
    rm -f "$MODDIR/.boot_incomplete" "$MODDIR/.boot_strikes"
    rv4a_log "config mounting failed; the audio HAL is left alone (see status)"
    return 0
  fi

  if rv4a_active "$MODDIR"; then
    exposed=no
    for c in $(rv4a_installed_configs "$P"); do
      rv4a_in_init grep -q "$RV4A_UUID" "$RV4A_ROOT$c" 2>/dev/null && exposed=yes
    done
    if [ "$exposed" = no ]; then
      case "$(cat "$MODDIR/status" 2>/dev/null)" in
        inactive:*) ;;
        *) rv4a_set_status "$MODDIR" "inactive: none of our config copies is visible (see boot.log)" ;;
      esac
      rm -f "$MODDIR/.boot_incomplete" "$MODDIR/.boot_strikes"
      rv4a_log "none of our config copies is visible; the audio HAL is left alone"
      return 0
    fi
  fi

  if ! rv4a_active "$MODDIR"; then
    rm -f "$MODDIR/.boot_incomplete" "$MODDIR/.boot_strikes"
    rv4a_log "our configs are inactive; nothing to watch"
    return 0
  fi

  # 1. The factory registers once it has loaded every library its config
  #    names. If it never does, the likeliest reason on this boot is us.
  registration_start="$(rv4a_now)"; registered=no; registration_restarts=0
  registration_pid="$host"
  while [ $(( $(rv4a_now) - registration_start )) -lt 120 ]; do
    if ! rv4a_root_session_alive; then
      rm -f "$MODDIR/.boot_incomplete" "$MODDIR/.boot_strikes"
      rv4a_log "root session ended while waiting for the factory; not an audio failure"
      return 0
    fi
    if rv4a_service_registered "$RV4A_FACTORY"; then registered=yes; break; fi
    pending="$(rv4a_pid_of_exe "$exe")"
    if [ -n "$pending" ] && [ -n "$registration_pid" ] && [ "$pending" != "$registration_pid" ]; then
      registration_restarts=$((registration_restarts + 1))
      if [ "$registration_restarts" -ge 3 ]; then
        rv4a_give_up "factory restarted three times before registration" "the audio HAL kept restarting"
        return 0
      fi
    fi
    [ -z "$pending" ] || registration_pid="$pending"
    sleep 1
  done
  j=$(( $(rv4a_now) - registration_start ))
  if [ "$registered" = no ]; then
    rv4a_give_up "$RV4A_FACTORY did not register within 120s of late_start" "the effect factory did not start"
    return 0
  fi

  host="$(rv4a_factory_pid)"
  exe="$(rv4a_factory_exe "$host")"
  FACTORY_SERVICE="$(rv4a_init_service "$host")"
  as="$(pidof audioserver 2>/dev/null | awk '{ print $1 }')"
  rv4a_log "factory registered after ${j}s: pid $host ($exe), audioserver pid $as"

  if [ "$NEEDS_ACTIVATION" = yes ] && [ -n "$host" ]; then
    rv4a_late_load_restart || return 0
  fi

  # 2. Watch from now on. Three restarts of the factory's process or of
  #    audioserver within three minutes is a crash loop, before or after boot
  #    completes. One on its own is not ours to judge.
  restarts=""
  booted=no; checked=no; t=0; quiet=0; snaps=0; unhealthy=0; health_age=0
  monitor_start="$(rv4a_now)"; quiet_since="$monitor_start"; last_health="$monitor_start"
  while rv4a_active "$MODDIR"; do
    if [ -n "$RV4A_MONITOR_LIMIT" ] && [ $t -ge "$RV4A_MONITOR_LIMIT" ]; then break; fi
    sleep "$STEP"; t=$((t + 1))
    if ! rv4a_root_session_alive; then
      rm -f "$MODDIR/.boot_incomplete" "$MODDIR/.boot_strikes"
      rv4a_log "root session ended; stopping the watch without counting an audio failure"
      return 0
    fi
    h="$(rv4a_pid_of_exe "$exe")"; [ -n "$h" ] || h="$(rv4a_factory_pid)"
    a="$(pidof audioserver 2>/dev/null | awk '{ print $1 }')"
    # A process that was not up yet at the first look is not a restart.
    [ -z "$host" ] && [ -n "$h" ] && host="$h"
    [ -z "$as" ] && [ -n "$a" ] && as="$a"
    if { [ -n "$h" ] && [ "$h" != "$host" ]; } || { [ -n "$a" ] && [ "$a" != "$as" ]; }; then
      now="$(rv4a_now)"
      rv4a_log "restart: factory $host -> $h, audioserver $as -> $a"
      [ -z "$h" ] || host="$h"
      [ -z "$a" ] || as="$a"
      quiet_since="$now"; checked=no
      restarts="$restarts $now"
      recent=""
      for stamp in $restarts; do
        [ $((now - stamp)) -gt 180 ] || recent="$recent $stamp"
      done
      restarts="$recent"
      if [ $snaps -lt 5 ]; then snaps=$((snaps + 1)); rv4a_save_logcat "$MODDIR" "after a restart" "restart$snaps"; fi
      n="$(rv4a_restart_window "$now" "$restarts")"
      if [ "$n" -ge 3 ]; then
        rv4a_give_up "$n restarts within 180s" "the audio HAL kept restarting"
        return 0
      fi
    fi

    # Registration alone is not liveness: a hung binder service stays listed.
    # Require successful version and descriptor queries, and bound every probe.
    # Missing processes and binder failures get a grace period, not an infinite wait.
    if [ -z "$h" ] || [ -z "$a" ] || ! rv4a_factory_responsive; then
      probe_now="$(rv4a_now)"
      [ "$unhealthy" != 0 ] || unhealthy="$probe_now"
      quiet_since="$probe_now"
      if [ $((probe_now - unhealthy)) -ge 30 ]; then
        rv4a_give_up "audio processes or binder unresponsive for 30s" "the audio HAL stopped responding"
        return 0
      fi
    else
      unhealthy=0
    fi

    if [ "$booted" = no ]; then
      if [ "$(rv4a_getprop sys.boot_completed)" = 1 ]; then
        booted=yes
      elif [ $(( $(rv4a_now) - monitor_start )) -ge 600 ]; then
        rv4a_log "boot did not complete within 600s; leaving the marker for post-fs-data"
        booted=never
      fi
    fi

    # 3. Once booted and quiet for 15 s: is our library in the factory, the
    #    version right and our config what the factory sees?
    sample_time="$(rv4a_now)"
    quiet=$((sample_time - quiet_since)); health_age=$((sample_time - last_health))
    if [ "$booted" = yes ] && [ $quiet -ge 15 ] && { [ "$checked" = no ] || [ "$health_age" -ge 60 ]; }; then
      health_age=0
      rv4a_health "$host" || return 0
      last_health="$(rv4a_now)"
      rm -f "$MODDIR/.boot_incomplete" "$MODDIR/.boot_strikes"
      [ "$checked" != no ] || rv4a_save_logcat "$MODDIR" "after boot" boot
      checked=yes
    fi
  done
}

# Resolve ownership from init's PID properties or a unique declaration, not
# guessed vendor service names. Unprovable ownership means no live activation.
rv4a_init_service() {
  if [ -n "$1" ]; then
    owner="$(getprop 2>/dev/null | sed -n "s/^\[init\.svc_debug_pid\.\([^]]*\)\]: \[$1\]$/\1/p" | head -n 1)"
    [ -z "$owner" ] || { echo "$owner"; return; }
  fi
  # Production builds may omit debug PID properties. Accept an exact, unique
  # executable match in init's declarations, never a basename/substring guess.
  binary="$(rv4a_factory_exe "$1")"
  [ -n "$binary" ] || binary="$(rv4a_prop factory_exe "$P")"
  [ -n "$binary" ] || return 0
  owners="$(for rc in "$RV4A_ROOT"/vendor/etc/init/*.rc "$RV4A_ROOT"/odm/etc/init/*.rc \
      "$RV4A_ROOT"/system/etc/init/*.rc "$RV4A_ROOT"/system/etc/init/hw/*.rc \
      "$RV4A_ROOT"/system_ext/etc/init/*.rc "$RV4A_ROOT"/product/etc/init/*.rc \
      "$RV4A_ROOT"/apex/*/etc/*.rc "$RV4A_ROOT"/apex/*/etc/init/*.rc; do
    [ ! -f "$rc" ] || awk -v exe="$binary" '$1 == "service" && $3 == exe { print $2 }' "$rc"
  done | sort -u)"
  [ "$(printf '%s\n' "$owners" | grep -c .)" = 1 ] || return 0
  case "$(rv4a_getprop "init.svc.$owners")" in
    running|restarting) echo "$owners" ;;
  esac
}

rv4a_restart_factory() {
  case "$FACTORY_SERVICE" in ''|*[!a-zA-Z0-9_.-]*) return 1 ;; esac
  old="$host"
  rv4a_log "asking init to restart $FACTORY_SERVICE (factory pid $old)"
  setprop ctl.restart "$FACTORY_SERVICE"
}

# Bounded recovery includes a binder round trip, not merely a new PID.
# Update the caller's host/as only when the replacement is responsive.
rv4a_wait_factory() {
  k=0; attempt_pid="$old"; attempt_restarts=0
  recovery_start="$(rv4a_now)"
  while [ $(( $(rv4a_now) - recovery_start )) -lt 30 ]; do
    rv4a_root_session_alive || return 1
    sleep 1; k=$((k + 1))
    new="$(rv4a_pid_of_exe "$exe")"; [ -n "$new" ] || new="$(rv4a_factory_pid)"
    if [ -n "$new" ] && [ "$new" != "$attempt_pid" ]; then
      attempt_pid="$new"; attempt_restarts=$((attempt_restarts + 1))
      # The first change is intentional. Two more before a usable factory
      # appears are enough to roll back, rather than let init keep crashing.
      [ "$attempt_restarts" -lt 3 ] || return 1
    fi
    if [ -n "$new" ] && [ "$new" != "$old" ] &&
       rv4a_service_registered "$RV4A_FACTORY" && rv4a_factory_responsive; then
      host="$new"
      as="$(pidof audioserver 2>/dev/null | awk '{ print $1 }')"
      return 0
    fi
  done
  return 1
}

# Runtime activation, regardless of manager or install-time environment.
# The core HAL may share this process. Do not use kill -9: init owns its
# lifecycle, and a failed activation must roll back before another restart.
rv4a_late_load_restart() {
  if grep -q "$LIB" "$RV4A_PROC/$host/maps" 2>/dev/null; then
    rv4a_log "late-load: $LIB is already loaded, nothing to restart"
    return 0
  fi
  listed=no
  for c in $(rv4a_installed_configs "$P"); do
    grep -q "$RV4A_UUID" "$RV4A_ROOT$c" 2>/dev/null && listed=yes
  done
  if [ "$listed" = no ]; then
    rv4a_log "late-load: none of our config copies is visible, so the audio HAL is left alone"
    return 0
  fi
  if ! rv4a_lib_visible "$MODDIR" || [ -z "$FACTORY_SERVICE" ]; then
    rv4a_unmount_configs "$MODDIR" >> "$MODDIR/boot.log" 2>&1
    rv4a_set_status "$MODDIR" "inactive: live activation needs a visible library and init service ownership; reboot with persistent root"
    rv4a_log "late-load: cannot safely activate; leaving the audio HAL alone"
    return 1
  fi
  if ! rv4a_restart_factory || ! rv4a_wait_factory; then
    if ! rv4a_root_session_alive; then
      rm -f "$MODDIR/.boot_incomplete" "$MODDIR/.boot_strikes"
      rv4a_log "root session ended during live activation; not counting an audio failure"
      return 1
    fi
    rv4a_give_up "late-load: factory failed its recovery check" "live audio activation failed"
    return 1
  fi
  rv4a_log "late-load: the factory is back as pid $host, audioserver pid $as"
}

# Repeated after boot and after process changes. Returns 1 when it gave up.
rv4a_health() {
  loaded=no
  grep -q "$LIB" "$RV4A_PROC/$1/maps" 2>/dev/null && loaded=yes
  ndk="$(rv4a_factory_ndk_versions "$1")"
  bv="$(rv4a_binder_version)"
  rv4a_log "factory pid $1: $LIB loaded: $loaded, interface library V${ndk:-none}, binder V${bv:-?}"
  bad=""
  if [ -n "$bv" ]; then
    [ "$bv" = "$VER" ] || bad="V$bv over binder"
  elif [ -n "$ndk" ]; then
    case " $ndk " in *" $VER "*) ;; *) bad="the V$ndk interface library" ;; esac
  fi
  if [ -n "$bad" ]; then
    rv4a_give_up "the factory has $bad, this install is V$VER" "the effect HAL version does not match"
    return 1
  fi
  seen=""; missing=""
  for c in $(rv4a_installed_configs "$P"); do
    if grep -q "$RV4A_UUID" "$RV4A_ROOT$c" 2>/dev/null; then seen="$seen $c"; else missing="$missing $c"; fi
  done
  [ -n "$missing" ] && rv4a_log "our lines are not visible in:$missing"
  if [ "$loaded" = yes ]; then
    rv4a_set_status "$MODDIR" "running, effect HAL V$VER, loaded by the effect factory"
    rv4a_log "steady with $LIB loaded; watchdog cleared"
  elif [ -z "$seen" ]; then
    rv4a_set_status "$MODDIR" "inactive: none of our config copies is visible (see boot.log)"
    rv4a_log "none of our configs is visible, so the factory cannot know the library"
  else
    if [ "$NEEDS_ACTIVATION" = yes ]; then
      rv4a_give_up "live activation did not load $LIB" "the effect factory rejected the library"
      return 1
    fi
    rv4a_set_status "$MODDIR" "installed, but the effect factory did not load the library (see boot.log)"
    rv4a_log "steady, but $LIB is not in the factory's memory: it reads another config, or could not load the library"
  fi
  return 0
}
