#!/usr/bin/env bash
# Host-side tests for the rooted engine module's installer and boot scripts.
#
#   bash magisk/tests/test_module.sh                     # with the host's sh
#   SH=dash bash magisk/tests/test_module.sh
#   BUSYBOX=/bin/busybox bash magisk/tests/test_module.sh
#
# BUSYBOX runs everything the way Magisk and KernelSU run module scripts:
# busybox's sh, with busybox's own awk, grep, sed and the rest first on PATH.
# Their behaviour differs from the GNU tools in ways that matter here.
#
# Builds sample device trees (effects configs laid out as real phones ship
# them, the effect loader's libraries with the names and folders written in
# them, a /proc with the audio HAL's process, root manager folders) and runs
# the real scripts against them through $RV4A_ROOT, with the device commands
# (getprop, service, ui_print, set_perm...) stubbed. Needs real symlinks, so
# run it on Linux or WSL.
set -u
# File lists are compared as text, so sort the same way everywhere.
export LC_ALL=C

HERE="$(cd "$(dirname "$0")" && pwd)"
MOD="$(cd "$HERE/.." && pwd)"
STUB="$HERE/stubs.sh"
SH="${SH:-sh}"
T="$(mktemp -d)"
trap '[ -n "${KEEP:-}" ] || rm -rf "$T"' EXIT
if [ -n "${BUSYBOX:-}" ]; then
  mkdir -p "$T/bin"
  for a in sh awk sed grep cmp head tail cut tr sort wc cat cp mv rm mkdir ln date \
           readlink basename dirname touch printf find ls stat; do
    ln -s "$BUSYBOX" "$T/bin/$a"
  done
  PATH="$T/bin:$PATH"
  SH="$BUSYBOX sh"
fi
pass=0; fail=0
ok() { if [ "$2" = 0 ]; then pass=$((pass + 1)); printf '  ok    %s\n' "$1"; else fail=$((fail + 1)); printf '  FAIL  %s\n' "$1"; fi; }
expect() { [ "$2" = "$3" ]; ok "$1 (got '$2')" $?; }
CR="$(printf '\r')"
TAB="$(printf '\t')"
UUID=f27317f4-c984-4de6-9a90-545759495bf2

# ---------------------------------------------------------------- fixtures
write() {  # write <file> <text> [crlf]
  mkdir -p "$(dirname "$1")"
  if [ "${3:-}" = crlf ]; then printf '%s\n' "$2" | sed "s/\$/$CR/" > "$1"; else printf '%s\n' "$2" > "$1"; fi
}

# The AOSP list most phones ship as audio_effects.xml.
AOSP_XML='<?xml version="1.0" encoding="UTF-8"?>
<audio_effects_conf version="2.0" xmlns="http://schemas.android.com/audio/audio_effects_conf/v2_0">
    <libraries>
        <library name="bundle" path="libbundlewrapper.so"/>
        <library name="reverb" path="libreverbwrapper.so"/>
        <library name="visualizer" path="libvisualizer.so"/>
    </libraries>
    <effects>
        <effect name="bassboost" library="bundle" uuid="8631f300-72e2-11df-b57e-0002a5d5c51b"/>
        <effect name="equalizer" library="bundle" uuid="ce772f20-847d-11df-bb17-0002a5d5c51b"/>
        <effect name="reverb_env_aux" library="reverb" uuid="4a387fc0-8ab3-11df-8bad-0002a5d5c51b"/>
        <effect name="visualizer" library="visualizer" uuid="d069d9e0-8329-11df-9168-0002a5d5c51b"/>
    </effects>
</audio_effects_conf>'

# Laid out like Samsung's audio_effects_sec.xml: blank lines between the
# sections, comments inside them, effect proxies with SW and HW halves, and
# pre and post processing chains after the effects.
SEC_XML='<?xml version="1.0" encoding="UTF-8"?>
<audio_effects_conf version="2.0" xmlns="http://schemas.android.com/audio/audio_effects_conf/v2_0">

    <libraries>
    <!-- A proxy library in front of the HW and SW halves of an effect -->
        <library name="proxy" path="libeffectproxy.so"/>
        <library name="offload" path="libaudioeffectoffload.so"/>
        <library name="bundle" path="libbundlewrapper.so"/>
        <library name="soundalive_sec" path="libaudiosaplus_sec.so"/>
        <library name="pre_processing" path="libaudiopreprocessing.so"/>
        <library name="dap" path="libswdap.so"/>
    </libraries>

    <effects>
        <effectProxy name="soundalive" library="proxy" uuid="05227ea0-50bb-11e3-ac69-0002a5d5c51b">
            <libsw library="soundalive_sec" uuid="cf65eb39-ce2f-48a8-a903-ceb818c06745"/>
            <libhw library="offload" uuid="0b2dbc60-50bb-11e3-988b-0002a5d5c51b"/>
        </effectProxy>
        <effect name="bassboost" library="bundle" uuid="8631f300-72e2-11df-b57e-0002a5d5c51b"/>
    <!-- Echo canceller -->
        <effect name="aec" library="pre_processing" uuid="62678340-e92c-11e2-91e2-0800200c9a66"/>
    <!-- Dolby offload -->
        <effectProxy name="dap_proxy" library="proxy" uuid="9d4921da-8225-4f29-aefa-39537a04bcaa">
            <libsw library="dap" uuid="6ab06da4-c516-4611-8166-452799218539"/>
            <libhw library="offload" uuid="a0c30891-8246-4aef-b8ad-d53e26da0253"/>
        </effectProxy>
    </effects>

    <preprocess>
        <stream type="voice_communication">
            <apply effect="aec"/>
        </stream>
    </preprocess>

    <postprocess>
        <stream type="music">
            <apply effect="soundalive"/>
        </stream>
    </postprocess>
</audio_effects_conf>'

# A plain list with nothing in <effects>, next to the real one.
EMPTY_XML='<?xml version="1.0" encoding="UTF-8"?>
<audio_effects_conf version="2.0" xmlns="http://schemas.android.com/audio/audio_effects_conf/v2_0">
    <libraries>
        <library name="bundle" path="libbundlewrapper.so"/>
    </libraries>
    <effects>
    </effects>
</audio_effects_conf>'

SPATIAL_XML='<?xml version="1.0" encoding="UTF-8"?>
<audio_effects_conf version="2.0" xmlns="http://schemas.android.com/audio/audio_effects_conf/v2_0">

    <libraries>
        <library name="spatializer" path="libswspatializer.so"/>
    </libraries>

    <effects>
        <effect name="spatializer" library="spatializer" uuid="ccd4cf09-a79d-46c2-9aae-06a1698d6c8f"/>
    </effects>

</audio_effects_conf>'

AOSP_CONF='# Default effects library configuration
libraries {
  bundle {
    path /vendor/lib/soundfx/libbundlewrapper.so
  }
  reverb {
    path /vendor/lib/soundfx/libreverbwrapper.so
  }
}

effects {
  bassboost {
    library bundle
    uuid 8631f300-72e2-11df-b57e-0002a5d5c51b
  }
  reverb_env_aux {
    library reverb
    uuid 4a387fc0-8ab3-11df-8bad-0002a5d5c51b
  }
}'

# fakebin <file> <strings...>: a file holding those strings between binary
# bytes, the way they sit in a library's string table.
fakebin() {
  f="$1"; shift
  mkdir -p "$(dirname "$f")"
  { printf '\177ELF\002\001\001'; for s in "$@"; do printf '\000%s' "$s"; done; printf '\000\377\376'; } > "$f"
}

# The strings each family of loader carries, as read from real firmware.
SAMSUNG_CFG="/system/etc /vendor/etc /vendor/etc/audio /vendor/etc/audio/sku_ _qssi audio_effects_conf audio_effects_sec.xml %s/%s"
SAMSUNG_EFF="/system/etc/audio_effects.conf /system/etc/audio_effects_model.xml /system/etc/audio_effects_tdm.xml /vendor/etc/audio_effects.conf /vendor/etc/audio_effects_spatializer.xml"
AOSP_CFG="/system/etc /vendor/etc /vendor/etc/audio/sku_ audio_effects.xml audio_effects_conf"
CLO_CFG="/odm/etc /system/etc /vendor/etc /vendor/etc/audio /vendor/etc/audio/sku_ _qssi audio_effects.xml audio_effects_conf"
ASUS_CFG="/system/etc /vendor/etc /vendor/etc/audio/sku_ audio_effects.xml audio_effects_AI2203.xml audio_effects_conf brand"
HONOR_CFG="/odm/etc/audio /system/etc /vendor/etc /vendor/etc/audio/sku_ audio_effects.xml audio_effects_conf"
XIAOMI_CFG="/odm/etc/audio/sku_ /system/etc /vendor/etc /vendor/etc/audio /vendor/etc/audio/sku_ _qssi audio_effects.xml audio_effects_conf"
AOSP_EFF="/system/etc/audio_effects.conf /vendor/etc/audio_effects.conf"

# loader <root> <libdir> <config strings> [effects strings]
loader() {
  # shellcheck disable=SC2086
  fakebin "$1$2/libeffectsconfig.so" $3
  # shellcheck disable=SC2086
  fakebin "$1$2/libeffects.so" ${4:-$AOSP_EFF}
  fakebin "$1$2/hw/android.hardware.audio.effect@7.0-impl.so" "EffectsFactory"
}

# hal <root> <libdir> [hidl version]: the audio HAL as /proc shows it, with
# the loader mapped from <libdir>. audioserver and an app (pids that are
# looked at first) map the system copy of the config parser, the HIDL client
# library and, by chance, a vendor library: neither is the HAL.
hal() {
  p="$1/proc/1234"; mkdir -p "$p"
  printf '/vendor/bin/hw/android.hardware.audio.service\000' > "$p/cmdline"
  ln -sfn /vendor/bin/hw/android.hardware.audio.service "$p/exe"
  {
    echo "5a00000000-5a00010000 r-xp 00000000 fd:05 11    /vendor/bin/hw/android.hardware.audio.service"
    echo "7a00000000-7a00010000 r-xp 00000000 fd:05 12    $2/libeffects.so"
    echo "7a10000000-7a10010000 r-xp 00000000 fd:05 13    $2/libeffectsconfig.so"
    echo "7a10010000-7a10011000 r--p 00010000 fd:05 13    $2/libeffectsconfig.so"
    [ -n "${3:-}" ] && echo "7a20000000-7a20010000 r-xp 00000000 fd:05 14    $2/hw/android.hardware.audio.effect@$3-impl.so"
    echo "7b00000000-7b00001000 rw-p 00000000 00:00 0 "
  } > "$p/maps"
  mkdir -p "$1/proc/100" "$1/proc/1000"
  printf '/system/bin/audioserver\000' > "$1/proc/100/cmdline"
  printf '%s\n' "7c00000000-7c00010000 r-xp 00000000 fd:03 21    /system/lib64/libeffectsconfig.so" \
    "7c10000000-7c10010000 r-xp 00000000 fd:03 22    /system/lib64/android.hardware.audio.effect@7.0.so" > "$1/proc/100/maps"
  printf 'com.example.player\000' > "$1/proc/1000/cmdline"
  echo "7d00000000-7d00010000 r-xp 00000000 fd:05 12    /vendor/lib64/libeffects.so" > "$1/proc/1000/maps"
}

props() {  # props <file> [extra lines]
  printf 'ro.build.version.sdk=36\nro.build.version.release=16\nro.product.model=SM-A176U1\n%s\n' "${2:-}" > "$1"
}

# A Galaxy A16/A17 5G: Exynos, HIDL effect HAL 7.0, Samsung's loader asking
# only for audio_effects_sec.xml. audio_effects.xml next to it is the AOSP
# list in CRLF, which nothing reads.
SAM_V="samsung/a17xnsxx/a17x:16/BP4A.251205.006/A176U1UES8BZI4:user/release-keys"
SAM_S="samsung/a17xnsxx/a17x:16/BP4A.251205.006/A176U1UES8BZI5:user/release-keys"
buildprops() {  # buildprops <root> <vendor build> <system build>
  write "$1/vendor/build.prop" "ro.vendor.build.date.utc=1764900000
ro.vendor.build.fingerprint=$2"
  write "$1/system/build.prop" "ro.system.build.fingerprint=$3
ro.build.version.sdk=36"
}
samsung() {  # samsung <root> [sec line ending]
  rm -rf "$1"
  buildprops "$1" "$SAM_V" "$SAM_S"
  write "$1/vendor/etc/audio_effects.xml" "$AOSP_XML" crlf
  write "$1/vendor/etc/audio_effects_sec.xml" "$SEC_XML" "${2:-}"
  write "$1/vendor/etc/audio_effects_spatializer.xml" "$SPATIAL_XML"
  write "$1/system/etc/audio_effects.xml" "$AOSP_XML"
  loader "$1" /vendor/lib64 "$SAMSUNG_CFG" "$SAMSUNG_EFF"
  loader "$1" /vendor/lib "$SAMSUNG_CFG" "$SAMSUNG_EFF"
  hal "$1" /vendor/lib64 7.0
}
props "$T/samsung.props" "ro.product.vendor.manufacturer=samsung"
props "$T/plain.props" "ro.product.vendor.manufacturer=Generic"

INSTUBS="$T/instubs.sh"
cat > "$INSTUBS" <<'EOF'
ui_print() { echo "$*"; }
abort() { echo "$*"; exit 1; }
set_perm() { echo "set_perm $*" >> "$MODPATH/.perms"; }
set_perm_recursive() { :; }
EOF

# install_case <name> <root> <props>: runs customize.sh as a root manager
# would, with the environment it sets. Leaves the module in $MP and the
# printed log in $LOGF.
install_case() {
  MP="$T/mod-$1"; LOGF="$T/install-$1.log"
  rm -rf "$MP"; mkdir -p "$MP/libs/arm64-v8a" "$MP/libs/armeabi-v7a"
  cp "$MOD/customize.sh" "$MOD/post-fs-data.sh" "$MOD/late-load.sh" "$MOD/service.sh" "$MOD/module.prop" "$MP/"
  cp -r "$MOD/common" "$MP/"
  echo "engine arm64" > "$MP/libs/arm64-v8a/libjamesdsp.so"
  echo "engine arm" > "$MP/libs/armeabi-v7a/libjamesdsp.so"
  magisk_default=""
  [ -z "${KSU:-}${APATCH:-}" ] && magisk_default=1
  ( export RV4A_ROOT="$2" PROPS="$3" MODPATH="$MP" ARCH="${ARCH:-arm64}" AIDL="${AIDL:-}" \
      KSU="${KSU:-}" KSU_VER="${KSU_VER:-}" KSU_VER_CODE="${KSU_VER_CODE:-}" \
      KSU_LATE_LOAD="${KSU_LATE_LOAD:-}" KSU_RUNTIME_MODE="${KSU_RUNTIME_MODE:-}" KSUD_VER="${KSUD_VER:-}" \
      APATCH="${APATCH:-}" APATCH_VER="${APATCH_VER:-}" APATCH_VER_CODE="${APATCH_VER_CODE:-}" \
      MAGISK_VER="${MAGISK_VER:-${magisk_default:+28.1}}" MAGISK_VER_CODE="${MAGISK_VER_CODE:-${magisk_default:+28100}}"
    $SH -c ". '$STUB'; . '$INSTUBS'; . '$MP/customize.sh'" ) > "$LOGF" 2>&1
}
show() { sed 's/^/        | /' "$1"; }
installs() {  # installs <label> <case> <root> <props>
  install_case "$2" "$3" "$4"; rc=$?
  ok "$1" $rc
  [ $rc = 0 ] || show "$LOGF"
}
refused() {  # refused <label> <case> <root> <props> <message fragment>
  install_case "$2" "$3" "$4"; rc=$?
  grep -q "$5" "$LOGF"; m=$?
  [ $rc != 0 ] && [ $m = 0 ] && [ ! -s "$MP/.source_config" ] && [ -z "$(staged)" ]; ok "$1" $?
  [ $rc != 0 ] && [ $m = 0 ] || show "$LOGF"
}
# Every staged config, by device path.
staged() { ( cd "$MP/system" 2>/dev/null && find . -name 'audio_effects*' -type f | sed 's|^\.||; s|^/etc/|/system/etc/|' | sort | tr '\n' ' ' ); }
# What strip_ours makes of a file, through the shell under test.
strip() { $SH -c ". '$MOD/common/patch_audio_config.sh'; strip_ours '$1'"; }
lines_added() { echo $(( $(wc -l < "$2") - $(awk 'END { print NR }' "$1") )); }

echo "== shell under test: $SH =="

# ---------------------------------------------------------------- Samsung
echo; echo "[1] Samsung: the loader reads audio_effects_sec.xml only"
R="$T/sam"; samsung "$R"
installs "A17-like phone installs" sam "$R" "$T/samsung.props"
expect "only the _sec list is patched" "$(staged)" "/vendor/etc/audio_effects_sec.xml "
O="$MP/system/vendor/etc/audio_effects_sec.xml"
grep -q "Loader: libeffectsconfig.so asks for audio_effects_sec.xml" "$LOGF"; ok "the log names the loader library and the name it asks for" $?
grep -q "^- Effect HAL: HIDL 7.0" "$LOGF"; ok "the log says HIDL 7.0" $?
grep -q "^- Registered in /vendor/etc/audio_effects_sec.xml" "$LOGF"; ok "the log says where it registered" $?
grep -q "^- Root: Magisk 28.1 (28100)" "$LOGF" && grep -q "^- Phone: SM-A176U1, Android 16 (API 36)" "$LOGF"; ok "root manager, version and phone in the log" $?
cmp -s <(grep '^[-!]' "$LOGF") <(grep '^[-!]' "$MP/install.log"); ok "install.log keeps the same lines" $?
expect "two lines added" "$(lines_added "$R/vendor/etc/audio_effects_sec.xml" "$O")" 2
strip "$O" > "$T/a"; strip "$R/vendor/etc/audio_effects_sec.xml" > "$T/b"
cmp -s "$T/a" "$T/b"; ok "taking our lines out gives the stock file back byte for byte" $?
l1="$(grep -n "<library name=\"jdsp\" path=\"libjamesdsp.so\"/>" "$O" | cut -d: -f1)"
l2="$(grep -n "</libraries>" "$O" | cut -d: -f1)"
e1="$(grep -n "<effect name=\"jamesdsp\" library=\"jdsp\" uuid=\"$UUID\"/>" "$O" | cut -d: -f1)"
e2="$(grep -n "</effects>" "$O" | cut -d: -f1)"
[ "$((l1 + 1))" = "$l2" ] && [ "$((e1 + 1))" = "$e2" ]; ok "our lines sit just before </libraries> and </effects>" $?
expect "indented like their neighbours" "$(grep -c '^        <library name="jdsp"\|^        <effect name="jamesdsp"' "$O")" 2
sig="$($SH -c ". '$MOD/common/patch_audio_config.sh'; config_sig '$R/vendor/etc/audio_effects_sec.xml'")"
expect ".source_config: the _sec list, measured without our lines" "$(grep -v '^#' "$MP/.source_config")" "/vendor/etc/audio_effects_sec.xml $sig"
expect ".source_config: and the vendor and system builds" "$(sed -n 's/^#build //p' "$MP/.source_config")" "$SAM_V $SAM_S"
expect "stock size measured the same way as wc" "$sig" "$(wc -c < "$R/vendor/etc/audio_effects_sec.xml" | tr -dc 0-9) $(wc -l < "$R/vendor/etc/audio_effects_sec.xml" | tr -dc 0-9)"
grep -q "audio_effects_sec.xml 0 0 0644 u:object_r:vendor_configs_file:s0" "$MP/.perms"; ok "the copy gets the vendor config label" $?
[ -f "$MP/system/vendor/lib64/soundfx/libjamesdsp.so" ] && [ -f "$MP/system/lib64/soundfx/libjamesdsp.so" ] && [ ! -d "$MP/libs" ]
ok "engine staged in vendor and system lib64/soundfx, package libs removed" $?
[ "$(cat "$MP/system/vendor/lib/soundfx/libjamesdsp.so")" = "engine arm" ] &&
  [ "$(cat "$MP/system/lib/soundfx/libjamesdsp.so")" = "engine arm" ] &&
  [ "$(cat "$MP/system/vendor/lib64/soundfx/libjamesdsp.so")" = "engine arm64" ]
ok "and the 32-bit engine in lib/soundfx, for a 32-bit audio HAL" $?

R="$T/sam2"; samsung "$R" crlf; write "$R/vendor/etc/audio_effects.xml" "$EMPTY_XML"
installs "_sec list in CRLF, empty plain list next to it" sam2 "$R" "$T/samsung.props"
O="$MP/system/vendor/etc/audio_effects_sec.xml"
expect "still only the _sec list" "$(staged)" "/vendor/etc/audio_effects_sec.xml "
expect "every line of the copy ends in CRLF, ours too" "$(grep -c "$CR\$" "$O")" "$(wc -l < "$O" | tr -dc 0-9)"
grep -q "(CRLF line endings kept)" "$LOGF"; ok "the log says the line endings were kept" $?
strip "$O" > "$T/a"; strip "$R/vendor/etc/audio_effects_sec.xml" > "$T/b"
cmp -s "$T/a" "$T/b"; ok "CRLF: taking our lines out gives the stock file back" $?

R="$T/sam3"; samsung "$R"
sed -i "s|</effects>|    <effect name=\"jamesdsp\" library=\"jdsp\" uuid=\"$UUID\"/>\n    </effects>|" "$R/vendor/etc/audio_effects_spatializer.xml"
installs "another JamesDSP mod left our effect in the spatializer list" sam3 "$R" "$T/samsung.props"
grep -q "audio_effects_spatializer.xml already lists this effect and is loaded first" "$LOGF"; ok "  it says that entry wins" $?

R="$T/sam4"; samsung "$R"; rm -rf "$R/proc" "$R/vendor/lib64" "$R/vendor/lib"
installs "Samsung loader unreadable: installs on a guess" sam4 "$R" "$T/samsung.props"
expect "  both the _sec and the plain list are patched" "$(staged)" "/vendor/etc/audio_effects.xml /vendor/etc/audio_effects_sec.xml "
grep -q "Could not read the effect loader; trying audio_effects_sec.xml audio_effects.xml" "$LOGF" &&
  grep -q "cannot be told, so each is patched" "$LOGF"; ok "  and says it is guessing" $?
expect "  .source_config tracks both" "$(grep -v '^#' "$MP/.source_config" | cut -d' ' -f1 | tr '\n' ' ')" "/vendor/etc/audio_effects_sec.xml /vendor/etc/audio_effects.xml "
R="$T/sam5"; samsung "$R"; rm -rf "$R/proc" "$R/vendor/lib64" "$R/vendor/lib"
installs "unreadable loader on another brand: audio_effects.xml only" sam5 "$R" "$T/plain.props"
expect "  the plain list" "$(staged)" "/vendor/etc/audio_effects.xml "
# AOSP's loader would take /vendor/etc, a Qualcomm one /vendor/etc/audio.
write "$R/vendor/etc/audio/audio_effects.xml" "$AOSP_XML"
installs "unreadable loader, lists in /vendor/etc/audio and /vendor/etc" sam5b "$R" "$T/plain.props"
expect "  what AOSP's order and Qualcomm's pick are both patched" "$(staged)" "/vendor/etc/audio/audio_effects.xml /vendor/etc/audio_effects.xml "
write "$R/vendor/etc/audio/sku_kalama/audio_effects.xml" "$AOSP_XML"; write "$R/vendor/etc/audio/sku_kalama_qssi/audio_effects.xml" "$AOSP_XML"
props "$T/qssi-guess.props" "ro.boot.product.vendor.sku=kalama
ro.vendor.qti.va_aosp.support=1"
installs "  and with sku and qssi folders" sam5c "$R" "$T/qssi-guess.props"
expect "  the sku folder and the qssi one" "$(staged)" "/vendor/etc/audio/sku_kalama/audio_effects.xml /vendor/etc/audio/sku_kalama_qssi/audio_effects.xml "

R="$T/sam6"; samsung "$R"; rm -rf "$R/proc"
installs "no HAL process found: the loader in /vendor/lib64 is read" sam6 "$R" "$T/samsung.props"
expect "  still only the _sec list" "$(staged)" "/vendor/etc/audio_effects_sec.xml "
grep -q "^- Effect HAL: no effect HAL process found" "$LOGF"; ok "  and the log says no HAL process was found" $?

R="$T/sam7"; samsung "$R"; hal "$R" /vendor/lib 7.0
installs "32-bit audio HAL" sam7 "$R" "$T/samsung.props"
grep -q "audio HAL is 32-bit; the armeabi-v7a engine is installed for it" "$LOGF"; ok "  the log says so" $?
[ "$(cat "$MP/system/vendor/lib/soundfx/libjamesdsp.so")" = "engine arm" ]; ok "  and the 32-bit engine is where it looks" $?
R="$T/sam8"; samsung "$R"; hal "$R" /vendor/lib 7.0
ARCH=arm installs "32-bit phone" sam8 "$R" "$T/samsung.props"
[ "$(cat "$MP/system/vendor/lib/soundfx/libjamesdsp.so")" = "engine arm" ] && [ ! -d "$MP/system/vendor/lib64" ] &&
  grep -q "^- Engine installed to lib/soundfx$" "$LOGF"; ok "  only the 32-bit engine, in lib/soundfx" $?

# ---------------------------------------------------------------- AOSP and vendor lists
echo; echo "[2] which folder wins"
aosp() {  # aosp <root> <loader strings>
  rm -rf "$1"
  write "$1/vendor/etc/audio_effects.xml" "$AOSP_XML"
  write "$1/system/etc/audio_effects.xml" "$AOSP_XML"
  loader "$1" /vendor/lib64 "$2"; hal "$1" /vendor/lib64 7.0
}
R="$T/aosp"; aosp "$R" "$AOSP_CFG"
installs "stock AOSP phone" aosp "$R" "$T/plain.props"
expect "  /vendor/etc, not /system/etc" "$(staged)" "/vendor/etc/audio_effects.xml "
grep -q "Loader: libeffectsconfig.so asks for audio_effects.xml" "$LOGF"; ok "  the log names audio_effects.xml" $?

write "$R/vendor/etc/audio/audio_effects.xml" "$AOSP_XML"
installs "AOSP loader ignores /vendor/etc/audio" aosp2 "$R" "$T/plain.props"
expect "  still /vendor/etc" "$(staged)" "/vendor/etc/audio_effects.xml "
R="$T/clo"; aosp "$R" "$CLO_CFG"; write "$R/vendor/etc/audio/audio_effects.xml" "$AOSP_XML"
installs "Qualcomm loader reads /vendor/etc/audio first" clo "$R" "$T/plain.props"
expect "  /vendor/etc/audio" "$(staged)" "/vendor/etc/audio/audio_effects.xml "

write "$R/vendor/etc/audio/sku_kalama/audio_effects.xml" "$AOSP_XML"
props "$T/sku.props" "ro.boot.product.vendor.sku=kalama"
installs "sku folder" sku "$R" "$T/sku.props"
expect "  /vendor/etc/audio/sku_kalama wins" "$(staged)" "/vendor/etc/audio/sku_kalama/audio_effects.xml "
installs "sku folder without the sku property" sku2 "$R" "$T/plain.props"
expect "  is not read" "$(staged)" "/vendor/etc/audio/audio_effects.xml "
write "$R/vendor/etc/audio/sku_kalama_qssi/audio_effects.xml" "$AOSP_XML"
props "$T/qssi.props" "ro.boot.product.vendor.sku=kalama
ro.vendor.qti.va_aosp.support=1"
installs "Qualcomm qssi sku folder" qssi "$R" "$T/qssi.props"
expect "  sku_kalama_qssi wins" "$(staged)" "/vendor/etc/audio/sku_kalama_qssi/audio_effects.xml "
R="$T/aosp-qssi"; aosp "$R" "$AOSP_CFG"
write "$R/vendor/etc/audio/sku_kalama/audio_effects.xml" "$AOSP_XML"; write "$R/vendor/etc/audio/sku_kalama_qssi/audio_effects.xml" "$AOSP_XML"
installs "a loader without _qssi" aosp-qssi "$R" "$T/qssi.props"
expect "  skips the qssi folder" "$(staged)" "/vendor/etc/audio/sku_kalama/audio_effects.xml "
R="$T/xiaomi"; aosp "$R" "$XIAOMI_CFG"; write "$R/odm/etc/audio/sku_nuwa/audio_effects.xml" "$AOSP_XML"
write "$R/vendor/etc/audio/sku_nuwa/audio_effects.xml" "$AOSP_XML"
props "$T/nuwa.props" "ro.boot.product.vendor.sku=nuwa"
installs "a loader naming /odm/etc/audio/sku_" xiaomi "$R" "$T/nuwa.props"
expect "  reads the /odm sku folder" "$(staged)" "/odm/etc/audio/sku_nuwa/audio_effects.xml "
R="$T/honor"; aosp "$R" "$HONOR_CFG"; write "$R/odm/etc/audio/audio_effects.xml" "$AOSP_XML"
installs "a loader naming /odm/etc/audio" honor "$R" "$T/plain.props"
expect "  reads it before /vendor/etc" "$(staged)" "/odm/etc/audio/audio_effects.xml "

R="$T/odm"; aosp "$R" "$AOSP_CFG"; write "$R/odm/etc/audio_effects.xml" "$AOSP_XML"
installs "/odm/etc" odm "$R" "$T/plain.props"
expect "  wins over /vendor/etc" "$(staged)" "/odm/etc/audio_effects.xml "
grep -q "audio_effects.xml 0 0 0644 u:object_r:vendor_configs_file:s0" "$MP/.perms"; ok "  with the vendor config label" $?
R="$T/odmlink"; aosp "$R" "$AOSP_CFG"; mkdir -p "$R/vendor/odm/etc"; ln -s vendor/odm "$R/odm"
write "$R/vendor/odm/etc/audio_effects.xml" "$AOSP_XML"
installs "/odm linked into /vendor" odmlink "$R" "$T/plain.props"
expect "  is named and staged by its real path" "$(staged)" "/vendor/odm/etc/audio_effects.xml "
R="$T/odmbad"; aosp "$R" "$AOSP_CFG"; write "$R/odm/etc/audio_effects.xml" "$(printf '%s\n' "$AOSP_XML" | sed '$d')"
installs "a broken /odm list (no closing root)" odmbad "$R" "$T/plain.props"
expect "  is passed over, as the loader passes it over" "$(staged)" "/vendor/etc/audio_effects.xml "

R="$T/asus"; aosp "$R" "$ASUS_CFG"; write "$R/vendor/etc/audio_effects_AI2203.xml" "$AOSP_XML"
installs "a loader naming two files (Asus)" asus "$R" "$T/plain.props"
expect "  both are patched" "$(staged)" "/vendor/etc/audio_effects.xml /vendor/etc/audio_effects_AI2203.xml "
grep -q "Loader: libeffectsconfig.so asks for audio_effects.xml audio_effects_AI2203.xml" "$LOGF" &&
  grep -q "cannot be told" "$LOGF"; ok "  and the log says why" $?
expect "  .source_config has a line for each" "$(grep -vc '^#' "$MP/.source_config")" 2
grep -q '^#build' "$MP/.source_config"; [ $? != 0 ]; ok "  and no build line where build.prop cannot be read" $?

# ---------------------------------------------------------------- .conf
echo; echo "[3] older phones: .conf only"
R="$T/conf"; rm -rf "$R"; write "$R/vendor/etc/audio_effects.conf" "$AOSP_CONF"; write "$R/system/etc/audio_effects.conf" "$AOSP_CONF"
write "$R/odm/etc/audio_effects.conf" "$AOSP_CONF"; loader "$R" /vendor/lib64 "$AOSP_CFG"; hal "$R" /vendor/lib64 2.0
installs ".conf-only phone" conf "$R" "$T/plain.props"
expect "  /vendor/etc/audio_effects.conf, never /odm's" "$(staged)" "/vendor/etc/audio_effects.conf "
O="$MP/system/vendor/etc/audio_effects.conf"
grep -q "path /system/lib/soundfx/libjamesdsp.so" "$O" && grep -q "uuid $UUID" "$O"; ok "  library and effect blocks added" $?
$SH -c ". '$MOD/common/patch_audio_config.sh'; validate_conf '$O'"; ok "  the copy passes validation" $?
rm "$R/vendor/etc/audio_effects.conf"
installs ".conf in /system/etc only" conf2 "$R" "$T/plain.props"
expect "  /system/etc/audio_effects.conf" "$(staged)" "/system/etc/audio_effects.conf "
[ -f "$MP/system/etc/audio_effects.conf" ]; ok "  staged under system/etc" $?
R="$T/confxml"; aosp "$R" "$AOSP_CFG"; write "$R/vendor/etc/audio_effects.conf" "$AOSP_CONF"
installs "XML and .conf both present" confxml "$R" "$T/plain.props"
expect "  the XML wins" "$(staged)" "/vendor/etc/audio_effects.xml "

# ---------------------------------------------------------------- refusals
echo; echo "[4] what the installer refuses"
R="$T/none"; rm -rf "$R"; mkdir -p "$R/vendor/etc"; loader "$R" /vendor/lib64 "$AOSP_CFG"
refused "no config at all" none "$R" "$T/plain.props" "There is nowhere to register"
AIDL=1 refused "AIDL HAL and no legacy config" aidl "$R" "$T/plain.props" "runs the AIDL audio effects HAL"
R="$T/aosp"; AIDL=1 installs "AIDL HAL with a legacy config installs" aidl2 "$R" "$T/plain.props"
grep -q "^- Effect HAL: AIDL" "$LOGF" && grep -q "BOTH the AIDL HAL" "$LOGF"; ok "  with a note" $?
grep -q "Use the AIDL module" "$LOGF"; ok "  which says which module it needs" $?
KSU=true KSU_VER=1.0.5 KSU_VER_CODE=11872 KSU_LATE_LOAD=1 AIDL=1 installs "AIDL HAL on late-load root" aidl3 "$R" "$T/plain.props"
grep -q "Use the AIDL module" "$LOGF"; ok "  is sent to the AIDL module too, which handles late-load" $?
mkdir -p "$R/data/adb/modules/rv4a_engine_aidl"
refused "the AIDL module already installed is refused" aidlm "$R" "$T/plain.props" "AIDL engine module is already installed"
touch "$R/data/adb/modules/rv4a_engine_aidl/remove"
installs "the AIDL module marked for removal is not in the way" aidlm2 "$R" "$T/plain.props"
rm -rf "$R/data/adb/modules/rv4a_engine_aidl"
R="$T/mini"; rm -rf "$R"; loader "$R" /vendor/lib64 "$AOSP_CFG"; mkdir -p "$R/vendor/etc"
printf '<audio_effects_conf><libraries><library name="a" path="a.so"/></libraries><effects></effects></audio_effects_conf>\n' > "$R/vendor/etc/audio_effects.xml"
refused "a one-line list is not patched" mini "$R" "$T/plain.props" "an unusual layout"
R="$T/proxy"; aosp "$R" "$AOSP_CFG"
sed -i "s|</effects>|        <effectProxy name=\"x\" library=\"proxy\" uuid=\"aaaa\">\n            <libsw library=\"other\" uuid=\"$UUID\"/>\n        </effectProxy>\n    </effects>|" "$R/vendor/etc/audio_effects.xml"
refused "our uuid already used inside an effect proxy" proxy "$R" "$T/plain.props" "in an entry this"

R="$T/comment"; aosp "$R" "$AOSP_CFG"
sed -i 's|^    <effects>|    <!-- old list, kept for reference\n    </effects>\n    -->\n    <effects>|' "$R/vendor/etc/audio_effects.xml"
installs "a closing tag inside a comment" comment "$R" "$T/plain.props"
O="$MP/system/vendor/etc/audio_effects.xml"
e1="$(grep -n "uuid=\"$UUID\"" "$O" | cut -d: -f1)"; e0="$(grep -n '^    <effects>' "$O" | cut -d: -f1)"
[ -n "$e1" ] && [ "$e1" -gt "$e0" ]; ok "  is not used: our effect goes in the real list" $?

# The checks a generated copy must pass, fed copies that are wrong on purpose.
val() { $SH -c ". '$MOD/common/patch_audio_config.sh'; validate_xml '$1' '$2'"; }
S="$T/aosp/vendor/etc/audio_effects.xml"; G="$T/mod-aosp/system/vendor/etc/audio_effects.xml"
val "$G" "$S"; ok "a good copy passes" $?
sed "s|^\(        <effect name=\"jamesdsp\".*\)$|    <!--\1-->|" "$G" > "$T/v1.xml"
val "$T/v1.xml" "$S"; [ $? != 0 ]; ok "our effect inside a comment fails" $?
grep -v 'name="jamesdsp"' "$G" > "$T/v2.xml"; echo "<effect name=\"jamesdsp\" library=\"jdsp\" uuid=\"$UUID\"/>" >> "$T/v2.xml"
val "$T/v2.xml" "$S"; [ $? != 0 ]; ok "our effect after the root element fails" $?
sed 's|ce772f20|ce772f21|' "$G" > "$T/v3.xml"
val "$T/v3.xml" "$S"; [ $? != 0 ]; ok "a changed stock line fails" $?
sed 's|\(<library name="jdsp".*\)|\1\n\1|' "$G" > "$T/v4.xml"
val "$T/v4.xml" "$S"; [ $? != 0 ]; ok "our library twice fails" $?
sed 's|\(<effect name="jamesdsp".*\)|\1\n\1|' "$G" > "$T/v5.xml"
val "$T/v5.xml" "$S"; [ $? != 0 ]; ok "our effect twice fails" $?
sed 's|\(<library name="jdsp".*\)|\1\n        <library name="jamesdsp" path="libjamesdsp.so"/>|' "$G" > "$T/v6.xml"
val "$T/v6.xml" "$S"; [ $? != 0 ]; ok "an extra entry in an older form fails" $?

# ---------------------------------------------------------------- what is ours
echo; echo "[4b] only entries this module wrote are taken out"
# Entries left by an earlier version, mounted over the list, go: whole lines
# and blocks matched exactly, whatever their indentation and line endings.
R="$T/legacy"; aosp "$R" "$AOSP_CFG"; write "$R/vendor/etc/audio_effects.xml" "$AOSP_XML" crlf
install_case legacy0 "$R" "$T/plain.props"; L0="$MP/system/vendor/etc/audio_effects.xml"
sed -i "s|^\(    <libraries>\)\(.*\)$|\1\2\n$TAB<library name=\"jamesdsp\" path=\"libjamesdsp.so\"/>  \2|; s|^\(    <effects>\)\(.*\)$|\1\2\n  <effect name=\"jamesdsp\" library=\"jamesdsp\" uuid=\"$UUID\"/>\2|" "$R/vendor/etc/audio_effects.xml"
installs "an earlier version's entries (tabs, CRLF, trailing blanks)" legacy "$R" "$T/plain.props"
cmp -s "$MP/system/vendor/etc/audio_effects.xml" "$L0"; ok "  are taken out: same copy as over the stock list" $?
R="$T/conflegacy"; rm -rf "$R"; loader "$R" /vendor/lib64 "$AOSP_CFG"; hal "$R" /vendor/lib64 2.0
write "$R/vendor/etc/audio_effects.conf" "$AOSP_CONF"; install_case conflegacy0 "$R" "$T/plain.props"
L0="$MP/system/vendor/etc/audio_effects.conf"
sed -i "s|^libraries {|libraries {\n  jamesdsp {\n    path /system/lib/soundfx/libjamesdsp.so\n  }|; s|^effects {|effects {\n  jamesdsp {\n    library jamesdsp\n    uuid $UUID\n  }|" "$R/vendor/etc/audio_effects.conf"
installs "an earlier version's .conf blocks" conflegacy "$R" "$T/plain.props"
cmp -s "$MP/system/vendor/etc/audio_effects.conf" "$L0"; ok "  are taken out whole" $?

# Anything else naming the engine stays where it is, and the install stops.
# Taking out every line that mentions it would take whatever else shares the
# line: another library, or the start of a comment.
R="$T/twoline"; aosp "$R" "$AOSP_CFG"
sed -i 's|^\(        <library name="visualizer".*\)$|\1\n        <library name="jamesdsp" path="libjamesdsp.so"/><library name="dap" path="libswdap.so"/>|' "$R/vendor/etc/audio_effects.xml"
refused "our old library sharing its line with another library" twoline "$R" "$T/plain.props" "in an entry this"
R="$T/opener"; aosp "$R" "$AOSP_CFG"
sed -i "s|^    </effects>|        <!-- <effect name=\"jamesdsp\" library=\"jdsp\" uuid=\"$UUID\"/>\n        <effect name=\"old\" library=\"bundle\" uuid=\"11111111-2222-3333-4444-555555555555\"/>\n        -->\n    </effects>|" "$R/vendor/etc/audio_effects.xml"
refused "our effect on the line that opens a comment" opener "$R" "$T/plain.props" "in an entry this"
HAND_CONF="$(printf '%s\n' "$AOSP_CONF" | sed "s|^libraries {|libraries {\n  jamesdsp {\n${TAB}path /vendor/lib/soundfx/libjamesdsp.so\n$TAB}|")"
R="$T/confhand"; rm -rf "$R"; loader "$R" /vendor/lib64 "$AOSP_CFG"; hal "$R" /vendor/lib64 2.0
write "$R/vendor/etc/audio_effects.conf" "$HAND_CONF"
refused ".conf: a block for our library in some other form" confhand "$R" "$T/plain.props" "in an entry this"

# The copy is compared with the original itself, so a line lost along with
# one of ours is noticed even where both files would reduce the same way.
S="$T/opener/vendor/etc/audio_effects.xml"
grep -v 'name="jamesdsp"' "$S" | sed "s|^    </libraries>|        <library name=\"jdsp\" path=\"libjamesdsp.so\"/>\n    </libraries>|; s|^    </effects>|        <effect name=\"jamesdsp\" library=\"jdsp\" uuid=\"$UUID\"/>\n    </effects>|" > "$T/v7.xml"
val "$T/v7.xml" "$S"; [ $? != 0 ]; ok "a copy that lost a comment opener with our line fails" $?
valc() { $SH -c ". '$MOD/common/patch_audio_config.sh'; validate_conf '$1' '$2'"; }
write "$T/aosp.conf" "$AOSP_CONF"
valc "$T/mod-conflegacy0/system/vendor/etc/audio_effects.conf" "$T/aosp.conf"; ok ".conf: a good copy passes against its original" $?
write "$T/hand.conf" "$HAND_CONF"
printf '%s\n' "$AOSP_CONF" | sed "/^  bundle {/,/^  }/d" |
  sed "s|^libraries {|libraries {\n  jdsp {\n    path /system/lib/soundfx/libjamesdsp.so\n  }|; s|^effects {|effects {\n  jamesdsp {\n    library jdsp\n    uuid $UUID\n  }|" > "$T/c1.conf"
valc "$T/c1.conf" "$T/hand.conf"; [ $? != 0 ]; ok ".conf: a copy that lost a stock block fails" $?
printf '%s\n' "$AOSP_CONF" |
  sed "s|^libraries {|libraries {\n  jamesdsp {\n    library jdsp\n    uuid $UUID\n  }|; s|^effects {|effects {\n  jdsp {\n    path /system/lib/soundfx/libjamesdsp.so\n  }|" > "$T/c2.conf"
valc "$T/c2.conf" "$T/aosp.conf"; [ $? != 0 ]; ok ".conf: our blocks in each other's section fail" $?

# ---------------------------------------------------------------- AML, other mods, updates
echo; echo "[5] AML, other modules, and updating over an earlier install"
R="$T/sam"; mkdir -p "$R/data/adb/modules/aml"
installs "with AML" aml "$R" "$T/samsung.props"
[ -f "$MP/aml.sh" ] && grep -q "patch_cfgs jamesdsp $UUID jdsp /system/lib/soundfx/libjamesdsp.so" "$MP/aml.sh" &&
  [ ! -f "$MP/.source_config" ] && [ -z "$(staged)" ]; ok "  aml.sh written, no config of our own" $?
grep -q "Effects list in use: /vendor/etc/audio_effects_sec.xml" "$LOGF"; ok "  the log still says which list the loader reads" $?
rm -rf "$R/data/adb/modules"
mkdir -p "$R/data/adb/modules/dolby/system/vendor/etc"; cp "$R/vendor/etc/audio_effects_sec.xml" "$R/data/adb/modules/dolby/system/vendor/etc/"
refused "an enabled module whose copy is the list in place" other "$R" "$T/samsung.props" "is still the copy from dolby"
sed -i 's|bassboost"|bassboost_dolby"|' "$R/data/adb/modules/dolby/system/vendor/etc/audio_effects_sec.xml"
installs "another module ships its own copy of the list" other1 "$R" "$T/samsung.props"
grep -q "Also replaced by: dolby" "$LOGF"; ok "  it is named" $?
cp "$R/vendor/etc/audio_effects_sec.xml" "$R/data/adb/modules/dolby/system/vendor/etc/"
touch "$R/data/adb/modules/dolby/disable"
installs "a disabled one, and nothing says since when: installs" other2 "$R" "$T/samsung.props"
grep -q "Also replaced by" "$LOGF"; [ $? != 0 ]; ok "  it is not named as a second copy" $?
grep -q "the same as the copy in dolby," "$LOGF" && grep -q "When that happened cannot be read" "$LOGF" && grep -q "reboot and install" "$LOGF"
ok "  but there is a warning to reboot first if it was switched off since" $?
rm -rf "$R/data/adb/modules"

# Another audio mod's copy still mounted over the list. Its files stay in
# place until the reboot after it is disabled, so a copy made from it carries
# that mod's entries, and on the next boot the real list differs and the boot
# check stops our mount.
MI_BASE='1 0 253:5 / / ro,relatime shared:1 - ext4 /dev/block/dm-5 ro,seclabel
22 1 253:6 / /vendor ro,relatime shared:2 - ext4 /dev/block/dm-6 ro,seclabel
40 1 253:40 / /data rw,nosuid,nodev,noatime shared:20 - f2fs /dev/block/dm-40 rw,seclabel'
bind_line() {  # bind_line <module>: Magisk binding that module's _sec list over the real one
  echo "90 22 253:40 /adb/modules/$1/system/vendor/etc/audio_effects_sec.xml /vendor/etc/audio_effects_sec.xml ro,relatime shared:2 - f2fs /dev/block/dm-40 rw,seclabel"
}
overlay_line() {  # overlay_line <module>: an overlay on /vendor with that module as a layer
  echo "95 1 0:60 / /vendor ro,relatime shared:3 - overlay KSU ro,seclabel,lowerdir=/data/adb/modules/$1/system/vendor:/vendor"
}
mounts() {  # mounts <root> [lines]: init's mount table
  r="$1"; shift; mkdir -p "$r/proc/1"
  printf '%s\n' "$MI_BASE" "$@" > "$r/proc/1/mountinfo"
}
booted() { mkdir -p "$1/proc"; printf 'cpu  10 0 20 300\nbtime %s\nprocesses 900\n' "$2" > "$1/proc/stat"; }
NOW="$(date +%s)"
V4="data/adb/modules/v4are/system/vendor/etc/audio_effects_sec.xml"
v4a() {  # v4a <root> [stock]: a Samsung phone with another mod in v4are, its list in place
  samsung "$1"; mkdir -p "$(dirname "$1/$V4")"
  if [ "${2:-}" = stock ]; then
    cp "$1/vendor/etc/audio_effects_sec.xml" "$1/$V4"
  else
    sed 's|^    </effects>|        <effect name="v4a" library="v4a_fx" uuid="90380da3-8536-4744-a6a3-5731970e640f"/>\n    </effects>|' \
      "$1/vendor/etc/audio_effects_sec.xml" > "$1/$V4"
    cp "$1/$V4" "$1/vendor/etc/audio_effects_sec.xml"
  fi
}
R="$T/v4a"; v4a "$R"; mounts "$R" "$(bind_line v4are)"
refused "another mod's list bound over the real one (Magisk)" v4a1 "$R" "$T/samsung.props" "is still the copy from v4are"
[ ! -d "$MP/system" ]; ok "  refused before anything is staged, the engine included" $?
grep -q "Disable or remove v4are, reboot, then" "$LOGF" && grep -q "install AML first" "$LOGF"; ok "  says what to do" $?
printf 'id=v4are
name=ViPER4Android FX RE
version=1.0
' > "$R/data/adb/modules/v4are/module.prop"
mkdir -p "$R/data/adb/modules/rv4a_engine"; touch "$R/data/adb/modules/rv4a_engine/disable"
refused "  named as the manager lists it" v4a1n "$R" "$T/samsung.props" "is still the copy from ViPER4Android FX RE (v4are)"
grep -q "Disable or remove ViPER4Android FX RE (v4are), reboot" "$LOGF"; ok "  in what to do too" $?
[ -f "$R/data/adb/modules/rv4a_engine/disable" ] && ! grep -q "Cleared a previous self-disable" "$LOGF"
ok "  and the installed module, switched off, is left switched off" $?
rm -rf "$R/data/adb/modules/rv4a_engine" "$R/data/adb/modules/v4are/module.prop"
touch "$R/data/adb/modules/v4are/disable"; booted "$R" $((NOW + 1000))
refused "  still refused once it is disabled, while it stays mounted" v4a2 "$R" "$T/samsung.props" "is still the copy from v4are"
rm -f "$R/data/adb/modules/v4are/disable"; touch "$R/data/adb/modules/v4are/remove"
refused "  and once it is marked for removal" v4a3 "$R" "$T/samsung.props" "is still the copy from v4are"
mounts "$R" "$(bind_line rv4a_engine)" "$(bind_line v4are)"
refused "  with our earlier copy under it, the one on top counts" v4a4 "$R" "$T/samsung.props" "is still the copy from v4are"
mounts "$R" "$(bind_line v4are)" "$(bind_line rv4a_engine)"
write "$R/vendor/etc/audio_effects_sec.xml" "$SEC_XML"
installs "our earlier copy on top of another mod's: installs" v4a5 "$R" "$T/samsung.props"
mounts "$R" "$(bind_line rv4a_engine_old)"
refused "a module whose name only starts like ours is not us" v4a6 "$R" "$T/samsung.props" "is still the copy from rv4a_engine_old"
mounts "$R" "91 22 0:70 /audio_effects_sec.xml /vendor/etc/audio_effects_sec.xml ro,relatime shared:2 - tmpfs magisk rw,seclabel"
installs "a mount of the real file (not from a module) is not another mod's" v4a7 "$R" "$T/samsung.props"
v4a "$R"; mkdir -p "$R/data/adb/modules/aml"; mounts "$R" "$(bind_line v4are)"
installs "with AML, another mod's list in place is left to AML" v4a8 "$R" "$T/samsung.props"
[ -f "$MP/aml.sh" ] && [ -z "$(staged)" ]; ok "  aml.sh written, no config of our own" $?

# An overlay does not say which layer a file comes from, so a module whose
# copy is the file in place is the owner while the mount table lists it as a
# layer, or, when the table names no module at all, while it is enabled.
R="$T/v4o"; v4a "$R"; mounts "$R"
refused "an enabled module whose copy is in place, no mount shown" v4o1 "$R" "$T/samsung.props" "is still the copy from v4are"
mounts "$R" "$(overlay_line v4are)"
refused "  and one the overlay lists as a layer" v4o1b "$R" "$T/samsung.props" "is still the copy from v4are"
v4a "$R" stock; touch "$R/data/adb/modules/v4are/skip_mount"; mounts "$R" "$(overlay_line dolby)"
installs "an enabled one the overlay does not list (skip_mount): installs" v4o1c "$R" "$T/samsung.props"
v4a "$R"
touch "$R/data/adb/modules/v4are/disable"; mounts "$R" "$(overlay_line v4are)"
refused "a disabled one that is still a layer of an overlay" v4o2 "$R" "$T/samsung.props" "is still the copy from v4are"
v4a "$R" stock; touch "$R/data/adb/modules/v4are/disable"; mounts "$R" "$(overlay_line dolby)"
installs "a disabled one the overlay does not list: installs" v4o3 "$R" "$T/samsung.props"
grep -q "When that happened cannot be read" "$LOGF"; [ $? != 0 ]; ok "  with no warning" $?
mounts "$R" "$(overlay_line v4are_extra)"
installs "  also beside a layer whose name only starts the same" v4o4 "$R" "$T/samsung.props"
# Nothing in the mount table names a module: the switch-off flag is
# compared with the boot time.
mounts "$R"; booted "$R" $((NOW + 1000))
installs "disabled before this boot, nothing mounted from modules: installs" v4o5 "$R" "$T/samsung.props"
grep -q "When that happened cannot be read" "$LOGF"; [ $? != 0 ]; ok "  with no warning" $?
v4a "$R"; touch "$R/data/adb/modules/v4are/disable"; mounts "$R"; booted "$R" $((NOW - 1000))
refused "disabled since this boot, nothing mounted from modules" v4o6 "$R" "$T/samsung.props" "is still the copy from v4are"
rm -f "$R/proc/stat" "$R/proc/1/mountinfo"
installs "disabled, since when cannot be told: installs" v4o7 "$R" "$T/samsung.props"
grep -q "the same as the copy in v4are" "$LOGF"; ok "  with a warning" $?
v4a "$R" stock; sed -i 's|bassboost"|bassboost_v4a"|' "$R/$V4"; mounts "$R"
installs "an enabled module with a different copy: installs" v4o8 "$R" "$T/samsung.props"
grep -q "Also replaced by: v4are" "$LOGF"; ok "  and it is named as a second copy" $?
rm -rf "$R/data/adb"

samsung "$R"; install_case fresh "$R" "$T/samsung.props"; FRESH="$MP"
# 4.4.0 put its lines straight after the opening tags, in the file the
# loader does not read; an update to it sees that copy mounted.
R="$T/upd"; samsung "$R"
sed -i "s|<libraries>|<libraries>\n        <library name=\"jdsp\" path=\"libjamesdsp.so\"/>|; s|<effects>|<effects>\n        <effect name=\"jamesdsp\" library=\"jdsp\" uuid=\"$UUID\"/>|" \
  "$R/vendor/etc/audio_effects_sec.xml"
installs "update over an older version's copy mounted on the list" upd "$R" "$T/samsung.props"
cmp -s "$MP/system/vendor/etc/audio_effects_sec.xml" "$FRESH/system/vendor/etc/audio_effects_sec.xml"; ok "  same copy as a fresh install" $?
cmp -s "$MP/.source_config" "$FRESH/.source_config"; ok "  same .source_config as a fresh install" $?
cp "$FRESH/system/vendor/etc/audio_effects_sec.xml" "$R/vendor/etc/audio_effects_sec.xml"
installs "reinstall over this version's own copy" upd2 "$R" "$T/samsung.props"
cmp -s "$MP/system/vendor/etc/audio_effects_sec.xml" "$FRESH/system/vendor/etc/audio_effects_sec.xml" &&
  cmp -s "$MP/.source_config" "$FRESH/.source_config"; ok "  same copy and record again" $?
# The list read may be the installed module's copy, still mounted from before
# a system update when the boot check could not see the real file (APatch
# with a metamodule mounts before it). A copy of that is the old release's.
R="$T/ota"; samsung "$R"; mkdir -p "$R/data/adb/modules"; cp -r "$FRESH" "$R/data/adb/modules/rv4a_engine"
cp "$FRESH/system/vendor/etc/audio_effects_sec.xml" "$R/vendor/etc/audio_effects_sec.xml"
installs "reinstall over our mounted copy, same build" ota1 "$R" "$T/samsung.props"
buildprops "$R" new-vendor-build "$SAM_S"
refused "  after a system update the boot check could not see" ota2 "$R" "$T/samsung.props" "made before a system update"
grep -q "Reboot once" "$LOGF"; ok "  says to reboot once, then install" $?
# That boot's check has set the module folder's copy aside already, but the
# mounted one stays until the next boot.
mv "$R/data/adb/modules/rv4a_engine/system/vendor/etc/audio_effects_sec.xml" "$R/data/adb/modules/rv4a_engine/system/vendor/etc/audio_effects_sec.xml.rejected"
refused "  also once the boot check has set its own copy aside" ota2b "$R" "$T/samsung.props" "made before a system update"
write "$R/vendor/etc/audio_effects_sec.xml" "$SEC_XML"
installs "  once the copy is no longer mounted it installs" ota3 "$R" "$T/samsung.props"
expect "  and records the new build" "$(sed -n 's/^#build //p' "$MP/.source_config")" "new-vendor-build $SAM_S"
rm -rf "$R/data/adb"
R="$T/sam"; mkdir -p "$R/data/adb/modules/rv4a_engine"; touch "$R/data/adb/modules/rv4a_engine/disable"
echo "rejected /x (failed validation)" > "$R/data/adb/modules/rv4a_engine/boot.log"
installs "update over a module that switched itself off" redisable "$R" "$T/samsung.props"
[ ! -f "$R/data/adb/modules/rv4a_engine/disable" ] && grep -q "Cleared a previous self-disable" "$LOGF"; ok "  the flag is cleared" $?
rm -rf "$R/data/adb"

# ---------------------------------------------------------------- root managers
echo; echo "[6] root managers"
R="$T/sam"
KSU=true KSU_VER=3.0.0 KSU_VER_CODE=30123 refused "KernelSU 3 without a metamodule" ksu3 "$R" "$T/samsung.props" "none is active (none installed)"
grep -q "meta-overlayfs" "$LOGF"; ok "  says what to install" $?
mkdir -p "$R/data/adb/modules/meta-overlayfs"; touch "$R/data/adb/modules/meta-overlayfs/metamount.sh"
ln -sfn modules/meta-overlayfs "$R/data/adb/metamodule"
KSU=true KSU_VER=3.0.0 KSU_VER_CODE=30123 installs "KernelSU 3 with meta-overlayfs" ksu3meta "$R" "$T/samsung.props"
grep -q "^- Root: KernelSU 3.0.0 (30123)" "$LOGF" && grep -q "^- Metamodule: meta-overlayfs$" "$LOGF"; ok "  version and metamodule in the log" $?
touch "$R/data/adb/modules/meta-overlayfs/disable"
KSU=true KSU_VER=3.0.0 KSU_VER_CODE=30123 refused "  a disabled metamodule does not count" ksu3dis "$R" "$T/samsung.props" "meta-overlayfs is disabled"
rm "$R/data/adb/modules/meta-overlayfs/disable" "$R/data/adb/modules/meta-overlayfs/metamount.sh"
KSU=true KSU_VER=3.0.0 KSU_VER_CODE=30123 refused "  nor one without metamount.sh" ksu3nomount "$R" "$T/samsung.props" "has no metamount.sh"
touch "$R/data/adb/modules/meta-overlayfs/metamount.sh"; rm "$R/data/adb/metamodule"
printf 'id=meta-overlayfs\nmetamodule=1\n' > "$R/data/adb/modules/meta-overlayfs/module.prop"
KSU=true KSU_VER=3.0.0 KSU_VER_CODE=30123 installs "  found through metamodule=1 when the link is missing" ksu3prop "$R" "$T/samsung.props"
rm -rf "$R/data/adb/modules"
mkdir -p "$R/data/adb"; fakebin "$R/data/adb/ksud" "post-fs-data.sh" "metamount.sh" "service.sh"
KSU=true refused "ksud that runs metamount.sh, no version given" ksubin "$R" "$T/samsung.props" "none is active"
fakebin "$R/data/adb/ksud" "post-fs-data.sh" "service.sh"
KSU=true KSU_VER_CODE=30500 installs "ksud without it wins over a fork's version code" ksubin2 "$R" "$T/samsung.props"
grep -q "not needed by this version" "$LOGF"; ok "  no metamodule needed" $?
rm -f "$R/data/adb/ksud"
KSU=true installs "KernelSU version unknown: installs" ksuunk "$R" "$T/samsung.props"
grep -q "Could not tell which KernelSU" "$LOGF" && grep -q "^- Root: KernelSU version unknown" "$LOGF"; ok "  with a warning" $?
KSU=true KSUD_VER=3.1.0 refused "  but a ksud -V of 3.x is enough to know" ksud3 "$R" "$T/samsung.props" "none is active"
KSU=true KSU_VER=1.0.5 KSU_VER_CODE=11872 installs "KernelSU 1.0.5 mounts by itself" ksu1 "$R" "$T/samsung.props"
KSU=true KSU_VER=1.0.5 KSU_VER_CODE=11872 KSU_LATE_LOAD=1 installs "late-load mode installs" late "$R" "$T/samsung.props"
grep -q "restarts the audio system once" "$LOGF" && [ -s "$MP/.source_config" ]; ok "  and says the audio system will restart" $?
KSU=true KSU_VER=1.0.5 KSU_VER_CODE=11872 KSU_RUNTIME_MODE=late-load installs "late-load mode (runtime mode) installs" late2 "$R" "$T/samsung.props"
grep -q "restarts the audio system once" "$LOGF"; ok "  and says so too" $?
APATCH=true APATCH_VER=11219 APATCH_VER_CODE=11219 refused "APatch 11219 without a metamodule" ap "$R" "$T/samsung.props" "This APatch only mounts"
APATCH=true APATCH_VER_CODE=11142 installs "older APatch mounts by itself" ap2 "$R" "$T/samsung.props"
touch "$R/data/adb/.litemode_enable"
APATCH=true APATCH_VER_CODE=11142 refused "  unless it is in lite mode" aplite "$R" "$T/samsung.props" "lite mode with OverlayFS off"
# From 11131 lite mode still mounts modules through OverlayFS when that is on
# and the kernel has it.
touch "$R/data/adb/.overlayfs_enable"
APATCH=true APATCH_VER_CODE=11142 refused "  lite mode, OverlayFS on, but no overlayfs in the kernel" aplite2 "$R" "$T/samsung.props" "lite mode with OverlayFS off"
printf 'nodev\tsysfs\nnodev\toverlay\n\text4\n' > "$R/proc/filesystems"
APATCH=true APATCH_VER_CODE=11142 installs "  lite mode with OverlayFS mounts" aplite3 "$R" "$T/samsung.props"
APATCH=true APATCH_VER_CODE=11107 refused "  but not before 11131" aplite4 "$R" "$T/samsung.props" "is in lite mode, which does not"
rm -f "$R/data/adb/.litemode_enable" "$R/data/adb/.overlayfs_enable" "$R/proc/filesystems"
mkdir -p "$R/data/adb/ap"
KSU=true KSU_VER=1.0.5 KSU_VER_CODE=11872 installs "an APatch folder left behind does not hide KernelSU" leftover "$R" "$T/samsung.props"
grep -q "^- Root: KernelSU" "$LOGF"; ok "  KernelSU it is" $?
mkdir -p "$R/data/adb/ksu"
installs "nor do KernelSU folders hide Magisk" leftover2 "$R" "$T/samsung.props"
grep -q "^- Root: Magisk" "$LOGF" && ! grep -q "Metamodule" "$LOGF"; ok "  Magisk, no metamodule talk" $?
rm -rf "$R/data/adb"

# ---------------------------------------------------------------- post-fs-data
echo; echo "[7] post-fs-data: watchdog, drift and our copies"
fresh() { R="$T/sam"; samsung "$R"; install_case boot "$R" "$T/samsung.props" >/dev/null; B="$MP"; C="$B/system/vendor/etc/audio_effects_sec.xml"; }
pfd() { RV4A_ROOT="$R" APATCH="${APATCH:-}" APATCH_VER_CODE="${APATCH_VER_CODE:-}" $SH "$B/post-fs-data.sh"; }
fresh; pfd
grep -q "source unchanged: /vendor/etc/audio_effects_sec.xml" "$B/boot.log" && grep -q "^ok .*audio_effects_sec.xml" "$B/boot.log"
ok "a clean boot checks the source and our copy" $?
[ -f "$B/.boot_incomplete" ] && [ ! -f "$B/skip_mount" ]; ok "boot marker set, nothing stopped" $?
grep -q "engine in the module: .*lib64/soundfx" "$B/boot.log"; ok "it says the engine is in the module (not that it is visible)" $?
echo "/vendor/etc/audio_effects_sec.xml $(wc -c < "$R/vendor/etc/audio_effects_sec.xml") $(wc -l < "$R/vendor/etc/audio_effects_sec.xml")" > "$B/.source_config"
rm -f "$B/.boot_incomplete"; pfd
grep -q "source unchanged" "$B/boot.log" && [ -f "$C" ]; ok "the one-line format of earlier installs still reads" $?
grep -q "^#build $SAM_V $SAM_S$" "$B/.source_config" && grep -q "^/vendor/etc/audio_effects_sec.xml " "$B/.source_config"
ok "  and the build it was checked on is added" $?
# An earlier install measured the file as it read it, which was a copy with
# our lines when one was mounted; on a manager that mounts before this runs
# that same copy is what is read now.
cp "$C" "$R/vendor/etc/audio_effects_sec.xml"
echo "/vendor/etc/audio_effects_sec.xml $(wc -c < "$C") $(wc -l < "$C")" > "$B/.source_config"
rm -f "$B/.boot_incomplete"; pfd
grep -q "source unchanged" "$B/boot.log" && [ -f "$C" ]; ok "  also when it was measured on a mounted copy" $?
fresh; cp "$C" "$R/vendor/etc/audio_effects_sec.xml"; pfd
grep -q "source unchanged" "$B/boot.log" && [ -f "$C" ]; ok "our own copy already mounted over the source is not a change" $?
# Mounted before the check (APatch with a metamodule), the list read is our
# copy, so a system update can only show in the build.
fresh; cp "$C" "$R/vendor/etc/audio_effects_sec.xml"; buildprops "$R" new-vendor-build "$SAM_S"; pfd
[ -f "$C.rejected" ] && [ -f "$B/skip_mount" ] && grep -q "SYSTEM UPDATED" "$B/boot.log" && grep -q "this boot still uses it" "$B/boot.log"
ok "our copy already mounted and a new build: set aside, mounting stopped from the next boot" $?
rm -f "$B/skip_mount"; pfd
grep -q "SYSTEM UPDATED" "$B/boot.log" && ! grep -q "build recorded" "$B/boot.log"
ok "  still seen with the module folder's copy set aside and the old one mounted" $?
fresh; printf 'junk\n' > "$C"; APATCH=true APATCH_VER_CODE=11282 pfd
grep -q "failed validation" "$B/boot.log" && grep -q "this boot still uses it" "$B/boot.log"
ok "APatch 11219 and later: a rejection says it applies from the next boot" $?
fresh; buildprops "$R" "$SAM_V" new-system-build; pfd
grep -q "source unchanged" "$B/boot.log" && [ -f "$C" ] && [ ! -f "$B/skip_mount" ] &&
  grep -q "^#build $SAM_V new-system-build$" "$B/.source_config" && [ "$(grep -c . "$B/.source_config")" = 2 ]
ok "a new build with the real list unchanged: recorded, nothing stopped" $?
fresh; sed -i 's|</effects>|        <effect name="new" library="bundle" uuid="11111111-2222-3333-4444-555555555555"/>\n    </effects>|' "$R/vendor/etc/audio_effects_sec.xml"; pfd
[ -f "$C.rejected" ] && [ ! -f "$C" ] && [ -f "$B/skip_mount" ] && grep -q "SOURCE CONFIG CHANGED" "$B/boot.log"
ok "a system update changed the list: our copy set aside, mounting stopped" $?
grep -q "another audio mod's copy" "$B/boot.log" && grep -q "still enabled, disable or remove it and reboot first" "$B/boot.log"
ok "  the log names another mod's copy as a cause too, and what to do" $?
rm -f "$B/.boot_incomplete"; pfd; [ ! -f "$C" ]; ok "  and it stays aside on the next boot" $?
# Switching from another audio mod: refused while its copy is mounted, even
# though it is disabled. After the reboot the real list is back, the install
# goes through, and the boot after keeps our copy.
R="$T/switch"; v4a "$R"; touch "$R/data/adb/modules/v4are/disable"; mounts "$R" "$(bind_line v4are)"
refused "switching mods: disabled, not rebooted yet" switch1 "$R" "$T/samsung.props" "is still the copy from v4are"
write "$R/vendor/etc/audio_effects_sec.xml" "$SEC_XML"; mounts "$R"; booted "$R" $((NOW + 1000))
install_case switch2 "$R" "$T/samsung.props"; ok "  after the reboot it installs" $?
B="$MP"; C="$B/system/vendor/etc/audio_effects_sec.xml"
expect "  the copy is made from the real list" "$(grep -c 'name="v4a"' "$C")" 0
pfd
grep -q "source unchanged: /vendor/etc/audio_effects_sec.xml" "$B/boot.log" && [ -f "$C" ] && [ ! -f "$B/skip_mount" ]
ok "  and the next boot keeps our copy" $?
fresh; rm "$R/vendor/etc/audio_effects_sec.xml"; pfd
[ -f "$C.rejected" ] && grep -q "SOURCE CONFIG GONE" "$B/boot.log"; ok "the list is gone: our copy set aside" $?
R="$T/asus"; install_case boot2 "$R" "$T/plain.props" >/dev/null; B="$MP"
sed -i 's|bassboost"|bassboost2"|' "$R/vendor/etc/audio_effects_AI2203.xml"; pfd
expect "one of two tracked lists changed: both copies set aside" "$(find "$B/system" -name '*.rejected' | wc -l | tr -dc 0-9)" 2
fresh; printf 'junk\n' > "$C"; pfd
[ -f "$C.rejected" ] && [ -f "$B/skip_mount" ] && grep -q "failed validation" "$B/boot.log"; ok "a damaged copy is rejected and mounting stopped" $?
R="$T/conf"; write "$R/vendor/etc/audio_effects.conf" "$AOSP_CONF"; install_case boot3 "$R" "$T/plain.props" >/dev/null; B="$MP"; pfd
grep -q "^ok .*audio_effects.conf" "$B/boot.log" && grep -q "source unchanged: /vendor/etc/audio_effects.conf" "$B/boot.log"
ok "a .conf copy passes the boot check" $?
fresh; mv "$B/system/vendor" "$B/vendor"; ln -s ../vendor "$B/system/vendor"; pfd
grep -q "^ok .*audio_effects_sec.xml" "$B/boot.log"; ok "KernelSU layout (system/vendor is a link): our copy is still checked" $?
fresh; pfd >/dev/null; pfd; grep -q "strike 1" "$B/boot.log" && [ -f "$C" ]; ok "one unfinished boot is a strike, nothing more" $?
pfd; [ -f "$B/disable" ] && [ -f "$C.disabled" ] && [ ! -f "$C" ]; ok "two unfinished boots: disabled, our copy set aside" $?
rm -f "$B/disable"; pfd; [ -f "$C" ] && grep -q "restored" "$B/boot.log"; ok "re-enabled: the copy comes back on the next boot" $?
# APatch from 11219 mounts before this runs, so a disable set here only helps
# the boot after: one unfinished boot is enough there.
fresh; pfd >/dev/null; APATCH=true APATCH_VER_CODE=11282 pfd
[ -f "$B/disable" ] && grep -q "strike 1 of 1" "$B/boot.log" && grep -q "off from the next boot" "$B/boot.log"
ok "APatch 11219 and later: disabled after one unfinished boot" $?
fresh; mkdir -p "$R/data/adb"; fakebin "$R/data/adb/apd" "post-fs-data" "metamount.sh"; pfd >/dev/null; APATCH=true pfd
[ -f "$B/disable" ]; ok "  also told by its daemon, with no version code" $?
fresh; pfd >/dev/null; APATCH=true APATCH_VER_CODE=11142 pfd
[ ! -f "$B/disable" ] && grep -q "strike 1 of 2" "$B/boot.log"; ok "  older APatch still gets two" $?
fresh; pfd >/dev/null; RV4A_ROOT="$R" KSU=true KSU_VER_CODE=30500 $SH "$B/post-fs-data.sh"
[ ! -f "$B/disable" ] && grep -q "strike 1 of 2" "$B/boot.log"; ok "  and so does KernelSU 3, which mounts after" $?
# KernelSU's late-load mode runs late-load.sh instead, after the phone has
# booted but before the mount: the same config checks, and no watchdog.
late() { RV4A_ROOT="$R" KSU=true KSU_LATE_LOAD=1 $SH "$B/late-load.sh"; }
fresh; late
grep -q "late-load" "$B/boot.log" && grep -q "source unchanged" "$B/boot.log" && grep -q "^ok .*audio_effects_sec.xml" "$B/boot.log" &&
  [ ! -f "$B/.boot_incomplete" ] && [ ! -f "$B/skip_mount" ]
ok "late-load: our copies are checked, and no boot marker is set" $?
[ -f "$B/.late_load" ]; ok "late-load: tells service.sh to restart the audio HAL" $?
pfd; [ ! -f "$B/.late_load" ]; ok "a normal boot clears that again" $?
fresh; sed -i 's|bassboost"|bassboost2"|' "$R/vendor/etc/audio_effects_sec.xml"; late
[ -f "$C.rejected" ] && [ -f "$B/skip_mount" ] && grep -q "SOURCE CONFIG CHANGED" "$B/boot.log"
ok "late-load: a list a system update changed keeps our copy out" $?
fresh; printf 'junk\n' > "$C"; late
[ -f "$C.rejected" ] && [ -f "$B/skip_mount" ]; ok "late-load: a damaged copy is kept out" $?
fresh; touch "$B/.boot_incomplete"; echo 1 > "$B/.boot_strikes"; late
[ ! -f "$B/disable" ] && [ -f "$C" ]; ok "late-load: a marker left by an earlier boot is not a strike" $?
shared() {  # the parts post-fs-data.sh keeps its own copy of
  { grep -E '^(XML|CONF)_(LIB|EFF|OLD)=' "$1"
    for f in drop_entries strip_ours has_ours build_id; do sed -n "/^$f() {/,/^}/p" "$1"; done; } | grep -v '^ *#'
}
a="$(shared "$MOD/common/patch_audio_config.sh" | sed "s/EFFECT_UUID/UUID/g")"
b="$(shared "$MOD/post-fs-data.sh")"
[ "$(printf '%s\n' "$a" | grep -c .)" -gt 36 ] && [ "$a" = "$b" ]; ok "post-fs-data's copies of the entries, strip_ours, has_ours and build_id match the installer's" $?

# ---------------------------------------------------------------- service
echo; echo "[8] service.sh: what the audio HAL can see"
svc() {  # svc <audioserver pids, one per call>
  printf '%s\n' $1 > "$T/as"
  cp "$T/samsung.props" "$T/svc.props"; echo "sys.boot_completed=1" >> "$T/svc.props"
  ( export RV4A_ROOT="$R" PROPS="$T/svc.props" AS_SEQ="$T/as" LOGCAT="$T/logcat" AIDL="${SVC_AIDL:-}"
    $SH -c ". '$STUB'; . \"\$0\"" "$B/service.sh" ) >/dev/null 2>&1
}
printf '%s\n' "01-01 00:00:00.000 1234 1234 E EffectsFactoryConfigLoader: Could not find library in effect path" > "$T/logcat"
fresh; pfd; svc "900"
grep -q "engine NOT visible at /vendor/lib64/soundfx" "$B/boot.log" &&
  grep -q "/vendor/etc/audio_effects_sec.xml does NOT list the engine" "$B/boot.log" &&
  grep -q "engine not loaded by the audio HAL" "$B/boot.log"
ok "nothing mounted: all three said plainly" $?
grep -q "logcat: .*EffectsFactoryConfigLoader" "$B/boot.log"; ok "the loader's own lines are kept" $?
[ ! -f "$B/.boot_incomplete" ]; ok "audioserver steady: marker cleared" $?
! grep -q "uses the AIDL effect HAL" "$B/boot.log"; ok "not loaded, no AIDL HAL: no AIDL advice" $?
fresh; pfd; SVC_AIDL=1; svc "900"; SVC_AIDL=
grep -q "uses the AIDL effect HAL" "$B/boot.log" && grep -q "install the AIDL module: https://" "$B/boot.log"
ok "not loaded on an AIDL phone: the log says which module it needs" $?
fresh; pfd; touch "$B/.late_load"; SVC_AIDL=1; svc "900"; SVC_AIDL=
grep -q "install the AIDL module: https://" "$B/boot.log"
ok "not loaded on an AIDL phone with late-load: also sent to the AIDL module" $?
fresh; pfd; svc "900"
mkdir -p "$R/vendor/lib64/soundfx"; cp "$B/system/vendor/lib64/soundfx/libjamesdsp.so" "$R/vendor/lib64/soundfx/"
cp "$C" "$R/vendor/etc/audio_effects_sec.xml"
echo "7e00000000-7e00010000 r-xp 00000000 fd:05 99    /vendor/lib64/soundfx/libjamesdsp.so" >> "$R/proc/1234/maps"
svc "900"
grep -q "engine visible at /vendor/lib64/soundfx" "$B/boot.log" &&
  grep -q "/vendor/etc/audio_effects_sec.xml lists the engine" "$B/boot.log" &&
  grep -q "engine loaded by pid 1234 (/vendor/bin/hw/android.hardware.audio.service)" "$B/boot.log"
ok "mounted and loaded: all three said" $?
SVC_AIDL=1; svc "900"; SVC_AIDL=
! grep -q "uses the AIDL effect HAL" "$B/boot.log"; ok "loaded on a phone with an AIDL factory: no advice" $?
# One pid for the wait, one for each of the two samples.
fresh; pfd; svc "900 900 901"
[ -f "$B/.boot_incomplete" ] && grep -q "audioserver restarted" "$B/boot.log" && grep -q "engine NOT visible" "$B/boot.log"
ok "audioserver restarted: marker kept, report still written" $?

# Late-load: the HAL is restarted once, and only with our list in place.
lsvc() {
  rm -f "$T/killed"
  cp "$T/samsung.props" "$T/svc.props"; echo "sys.boot_completed=1" >> "$T/svc.props"
  ( export RV4A_ROOT="$R" PROPS="$T/svc.props" AS_SEQ="$T/as" LOGCAT="$T/logcat" KILLED="$T/killed" HAL_RESTART="${HAL_RESTART:-}"
    $SH -c ". '$STUB'; . \"\$0\"" "$B/service.sh" ) >/dev/null 2>&1
}
fresh; hal "$R" /vendor/lib64 7.0; late
grep -q "$UUID" "$R/vendor/etc/audio_effects_sec.xml" && sed -i "/$UUID/d" "$R/vendor/etc/audio_effects_sec.xml"
lsvc
[ ! -f "$T/killed" ] && grep -q "late-load: no effect list the HAL reads names the engine" "$B/boot.log"
ok "late-load, our list not mounted: the audio HAL is left alone" $?
cp "$C" "$R/vendor/etc/audio_effects_sec.xml"
HAL_RESTART=1300 lsvc
[ "$(cat "$T/killed" 2>/dev/null)" = "-9 1234" ] && grep -q "late-load: restarting the audio HAL (pid 1234)" "$B/boot.log" &&
  grep -q "late-load: the audio HAL is back as pid 1300" "$B/boot.log" && grep -q "engine loaded by pid 1300" "$B/boot.log"
ok "late-load, our list mounted: the audio HAL is restarted once and loads the engine" $?
[ ! -f "$B/.boot_incomplete" ] || ! grep -q "audioserver restarted" "$B/boot.log"; ok "  and the restart is not taken for a crash" $?
HAL_RESTART=1400 lsvc
[ ! -f "$T/killed" ] && grep -q "late-load: the engine is already loaded" "$B/boot.log"
ok "late-load, engine already loaded: nothing is restarted" $?
fresh; hal "$R" /vendor/lib64 7.0; late; cp "$C" "$R/vendor/etc/audio_effects_sec.xml"; touch "$B/skip_mount"
lsvc
[ ! -f "$T/killed" ] && grep -q "late-load: skip_mount is set" "$B/boot.log"; ok "late-load, skip_mount set: nothing is restarted" $?
fresh; hal "$R" /vendor/lib64 7.0; late; cp "$C" "$R/vendor/etc/audio_effects_sec.xml"
lsvc
[ "$(cat "$T/killed" 2>/dev/null)" = "-9 1234" ] && grep -q "did not come back" "$B/boot.log"
ok "late-load, the HAL does not come back: said so" $?

# ---------------------------------------------------------------- scripts
echo; echo "[9] scripts"
for s in "$MOD"/customize.sh "$MOD"/post-fs-data.sh "$MOD"/late-load.sh "$MOD"/service.sh "$MOD"/common/*.sh; do
  $SH -n "$s"; ok "$(basename "$s") parses" $?
  grep -q "$CR" "$s"; [ $? != 0 ]; ok "$(basename "$s") has unix line endings" $?
done

echo; echo "$pass passed, $fail failed"
[ $fail = 0 ]
