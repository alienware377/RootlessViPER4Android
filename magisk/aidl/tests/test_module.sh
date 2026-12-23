#!/usr/bin/env bash
# Host-side tests for the AIDL module's installer and boot scripts.
#
#   bash magisk/aidl/tests/test_module.sh                    # with the host's sh
#   SH="busybox sh" bash magisk/aidl/tests/test_module.sh    # as Magisk/KernelSU run it
#
# Builds fake device trees (VINTF manifests, effect configs, a fake /proc with
# the factory's maps, module folders) and runs the real scripts against them
# through $RV4A_ROOT and $RV4A_PROC, with the device commands (getprop,
# service, mount, ui_print, set_perm...) stubbed. Needs real symlinks, so run
# it on Linux or WSL.
set -u

HERE="$(cd "$(dirname "$0")" && pwd)"
MOD="$HERE/../module"
STUB="$HERE/service_stubs.sh"
SH="${SH:-sh}"
T="$(mktemp -d)"
trap '[ -n "${KEEP:-}" ] || rm -rf "$T"' EXIT
pass=0; fail=0
ok() { if [ "$2" = 0 ]; then pass=$((pass + 1)); printf '  ok    %s\n' "$1"; else fail=$((fail + 1)); printf '  FAIL  %s\n' "$1"; fi; }
expect() { [ "$2" = "$3" ]; ok "$1 (got '$2')" $?; }
run() { $SH -c ". '$MOD/common/aidl_common.sh'; $1"; }   # one function call in the shell under test
CR="$(printf '\r')"
export CLOCK="$T/clock"; echo 1000 > "$CLOCK"

# ---------------------------------------------------------------- fixtures
mkcfg() {  # mkcfg <file> [crlf|mixed] [nofinal]
  mkdir -p "$(dirname "$1")"
  body='<?xml version="1.0" encoding="UTF-8"?>
<audio_effects_conf version="2.0" xmlns="http://schemas.android.com/audio/audio_effects_conf/v2_0">
    <libraries>
        <library name="bundle" path="libbundleaidl.so"/>
        <library name="dynamics_processing" path="libdynamicsprocessingaidl.so"/>
    </libraries>
    <!-- a note
    </effects>
    -->
    <effects>
        <effect name="bassboost" library="bundle" uuid="8631f300-72e2-11df-b57e-0002a5d5c51b" type="0634f220-ddd4-11db-a0fc-0002a5d5c51b"/>
        <effectProxy name="visualizer" uuid="1d0a1a53-7d5d-48f2-8e71-27fbd10d842c">
            <libsw library="visualizer_sw" uuid="d069d9e0-8329-11df-9168-0002a5d5c51b"/>
        </effectProxy>
    </effects>
    <postprocess>
        <stream type="music">
            <apply effect="bassboost"/>
        </stream>
    </postprocess>
</audio_effects_conf>'
  case "${2:-}" in
    crlf) printf '%s' "$body" | sed "s/\$/$CR/" > "$1" ;;
    mixed) printf '%s\n' "$body" | sed "3,9s/\$/$CR/" > "$1" ;;
    *) printf '%s\n' "$body" > "$1" ;;
  esac
  if [ "${3:-}" = nofinal ]; then printf '%s' "$(cat "$1")" > "$1.t" && mv "$1.t" "$1"; fi
}
mkvintf() {  # mkvintf <file> <version or "none"> [format]
  mkdir -p "$(dirname "$1")"
  v=""; [ "$2" != none ] && v="<version>$2</version>"
  cat > "$1" <<EOF
<manifest version="8.0" type="device">
    <hal format="hidl">
        <name>android.hardware.audio.effect</name>
        <transport>hwbinder</transport>
        <version>7.0</version>
    </hal>
    <!-- <hal format="aidl"><name>android.hardware.audio.effect</name><version>9</version></hal> -->
    <hal format="${3:-aidl}">
        <name>android.hardware.audio.effect</name>
        $v
        <fqname>IFactory/default</fqname>
    </hal>
    <hal format="aidl">
        <name>android.hardware.audio.core</name>
        <version>3</version>
    </hal>
</manifest>
EOF
}
# mkfactory <root> <exe path> <mapped ndk versions> [strings in the binary]
# A fake /proc/100 for the factory and a fake binary under the device root.
mkfactory() {
  mkdir -p "$1/proc/100" "$1/proc/1" "$(dirname "$1$2")"
  ln -sfn "$2" "$1/proc/100/exe"
  : > "$1/proc/100/maps"
  for v in $3; do echo "7f00 r-xp 0 0:0 1 /vendor/lib64/android.hardware.audio.effect-V$v-ndk.so" >> "$1/proc/100/maps"; done
  echo "7f01 r-xp 0 0:0 1 /vendor/lib64/libaudioeffecthal.qti.so" >> "$1/proc/100/maps"
  printf 'ELF\001\002%s\001\002' "${4:-}" | tr ' ' '\001' > "$1$2"
  : > "$1/proc/1/mountinfo"
}
props() {  # props <file> <fingerprint> [sku] [extra lines]
  printf 'ro.build.version.sdk=35\nro.build.version.release=15\nro.product.model=Phone\nro.vendor.build.fingerprint=%s\nro.boot.product.vendor.sku=%s\n%s' \
    "$2" "${3:-}" "${4:-}" > "$1"
}

echo "== shell under test: $SH =="

# ---------------------------------------------------------------- VINTF
echo; echo "[1] effect HAL version: manifests, binder and the loaded library"
R="$T/v1"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 3
expect "single declaration, V3 (hidl entry and commented block ignored)" "$(RV4A_ROOT=$R run rv4a_vintf_effect_version)" 3
R="$T/v2"; mkvintf "$R/vendor/etc/vintf/manifest/audio.xml" none
expect "no <version> means V1" "$(RV4A_ROOT=$R run rv4a_vintf_effect_version)" 1
R="$T/v3"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 2; mkvintf "$R/odm/etc/vintf/manifest.xml" 4
expect "two manifests disagreeing gives no answer" "$(RV4A_ROOT=$R run rv4a_vintf_effect_version)" ""
R="$T/v4"; mkvintf "$R/apex/com.vendor.audio/etc/vintf/audio.xml" 4
expect "a declaration in an APEX fragment counts" "$(RV4A_ROOT=$R run rv4a_vintf_effect_version)" 4
L="$T/leftover"; mkdir -p "$L/data/adb/ksu" "$L/data/adb/magisk"
expect "Magisk with a leftover KernelSU folder is Magisk" "$(KSU= RV4A_ROOT=$L run rv4a_root_impl)" Magisk
expect "KSU=false does not count" "$(KSU=false RV4A_ROOT=$L run rv4a_root_impl)" Magisk
expect "KernelSU's variable beats a leftover Magisk folder" "$(KSU=true RV4A_ROOT=$L run rv4a_root_impl)" KernelSU
R="$T/v5"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 2 hidl
expect "only an HIDL declaration gives no answer" "$(RV4A_ROOT=$R run rv4a_vintf_effect_version)" ""
expect "binder answer wins over the manifest" "$(run 'rv4a_choose_version 2 2 4')" "2 binder"
expect "binder and loaded library disagree: conflict" "$(run 'rv4a_choose_version 3 2 3' | cut -d' ' -f1)" conflict
expect "binder picks among several loaded libraries" "$(run "rv4a_choose_version 3 '2 3' ''")" "3 binder"
expect "no binder answer: the loaded library" "$(run "rv4a_choose_version '' 2 4")" "2 mapped"
expect "no binder answer, two libraries loaded: conflict" "$(run "rv4a_choose_version '' '2 3' 3" | cut -d' ' -f1)" conflict
expect "linked statically: the manifest" "$(run "rv4a_choose_version '' '' 3")" "3 manifest"
expect "nothing at all" "$(run "rv4a_choose_version '' '' ''")" none
expect "binder answer parsed from service call" "$(BINDER_V=3 $SH -c ". '$MOD/common/aidl_common.sh'; . '$STUB'; rv4a_binder_version")" 3
expect "an error from service call gives no answer" "$($SH -c ". '$MOD/common/aidl_common.sh'; service() { echo 'Result: Parcel(fffffffc 00000000 ...)'; }; rv4a_binder_version")" ""
expect "spaces inside the bracket (Android 17, #36)" "$($SH -c ". '$MOD/common/aidl_common.sh'; service() { echo \"Result: Parcel( 00000000 00000002   '........')\"; }; rv4a_binder_version")" 2
expect "reply split over lines with offsets" "$($SH -c ". '$MOD/common/aidl_common.sh'; service() { printf 'Result: Parcel(\n  0x00000000: 00000000 00000004 00000000 00000000 \"................\")\n'; }; rv4a_binder_version")" 4
expect "spaced error reply still gives no answer" "$($SH -c ". '$MOD/common/aidl_common.sh'; service() { echo 'Result: Parcel( fffffffc 00000000 ...)'; }; rv4a_binder_version")" ""
expect "no reply at all" "$($SH -c ". '$MOD/common/aidl_common.sh'; service() { :; }; rv4a_binder_version")" ""
expect "a missing factory is not 'found'" "$(NO_FACTORY=1 $SH -c ". '$MOD/common/aidl_common.sh'; . '$STUB'; rv4a_service_registered x && echo yes || echo no")" no

# ---------------------------------------------------------------- config choice
echo; echo "[2] which configs the factory may read"
R="$T/c1"; mkcfg "$R/vendor/etc/audio_effects_config.xml"; mkcfg "$R/vendor/etc/audio/sku_kalama/audio_effects_config.xml"
mkcfg "$R/system/etc/audio_effects_config.xml"; mkfactory "$R" /vendor/bin/hw/audiohalservice.qti 2
props "$T/c1.props" fp kalama
expect "primary: Qualcomm sku folder wins over /vendor/etc" "$(RV4A_ROOT=$R RV4A_PROPS=$T/c1.props run 'rv4a_primary_config ""')" /vendor/etc/audio/sku_kalama/audio_effects_config.xml
props "$T/c1b.props" fp ""
expect "primary without a sku: /vendor/etc" "$(RV4A_ROOT=$R RV4A_PROPS=$T/c1b.props run 'rv4a_primary_config ""')" /vendor/etc/audio_effects_config.xml
expect "every copy is a candidate, primary first" \
  "$(RV4A_ROOT=$R RV4A_PROPS=$T/c1.props run 'rv4a_candidate_configs "" audio_effects_config.xml' | tr '\n' ' ')" \
  "/vendor/etc/audio/sku_kalama/audio_effects_config.xml /vendor/etc/audio_effects_config.xml /system/etc/audio_effects_config.xml "
mkcfg "$R/odm/etc/audio_effects_config.xml"
expect "/odm/etc wins over everything" "$(RV4A_ROOT=$R RV4A_PROPS=$T/c1.props run 'rv4a_primary_config ""')" /odm/etc/audio_effects_config.xml
R="$T/c2"; mkdir -p "$R/vendor/odm/etc"; ln -s vendor/odm "$R/odm"; mkcfg "$R/vendor/odm/etc/audio_effects_config.xml"
expect "/odm linked into /vendor is listed once, by its real path" \
  "$(RV4A_ROOT=$R RV4A_PROPS=$T/c1b.props run 'rv4a_candidate_configs "" audio_effects_config.xml' | tr '\n' ' ')" "/vendor/odm/etc/audio_effects_config.xml "
R="$T/c3"; mkfactory "$R" /apex/com.android.hardware.audio.exynos/bin/hw/android.hardware.audio.service-aidl.exynos "" \
  "audio_effects_config_sec.xml /vendor/etc/audio/"
mkcfg "$R/vendor/etc/audio_effects_config.xml"; mkcfg "$R/vendor/etc/audio_effects_config_sec.xml" mixed
expect "Samsung: the _sec name written in the factory is read too" \
  "$(RV4A_ROOT=$R RV4A_PROC=$R/proc RV4A_PROPS=$T/c1b.props run 'rv4a_config_names 100' | tr '\n' ' ')" "audio_effects_config.xml audio_effects_config_sec.xml "
expect "the factory's APEX name" "$(RV4A_ROOT=$R RV4A_PROC=$R/proc run 'rv4a_factory_apex 100')" com.android.hardware.audio.exynos
R="$T/c4"; mkfactory "$R" /vendor/bin/hw/audiohalservice.qti 2 "audio_effects_config_stub.xml"
expect "the stub config is ignored outside stub mode" "$(RV4A_ROOT=$R RV4A_PROC=$R/proc RV4A_PROPS=$T/c1b.props run 'rv4a_config_names 100' | tr '\n' ' ')" "audio_effects_config.xml "
props "$T/c4.props" fp "" "vendor.audio.hal.stubmode=true"
expect "and read in stub mode" "$(RV4A_ROOT=$R RV4A_PROC=$R/proc RV4A_PROPS=$T/c4.props run 'rv4a_config_names 100' | tr '\n' ' ')" "audio_effects_config.xml audio_effects_config_stub.xml "
R="$T/c5"; mkfactory "$R" /vendor/bin/hw/android.hardware.audio.service-aidl.aoc 3 "/vendor/etc/audio_effects_config.xml external_library.cc"
expect "Pixel: the path built into the factory" "$(RV4A_ROOT=$R RV4A_PROC=$R/proc run 'rv4a_builtin_config_path 100')" /vendor/etc/audio_effects_config.xml
mkdir -p "$R/proc/200"; ln -sfn /system/bin/audioserver "$R/proc/200/exe"
echo "7f00 r-xp 0 0:0 1 /system/lib64/android.hardware.audio.effect-V3-ndk.so" > "$R/proc/200/maps"
mv "$R/proc/100" "$R/proc/300"
expect "fallback pid search skips audioserver" "$(RV4A_ROOT=$R RV4A_PROC=$R/proc $SH -c ". '$MOD/common/aidl_common.sh'; dumpsys() { :; }; rv4a_factory_pid")" 300
mkdir -p "$R/proc/2201"; ln -sfn /vendor/bin/hw/vendor.audio.helper "$R/proc/2201/exe"
echo "7f00 r-xp 0 0:0 1 /vendor/lib64/android.hardware.audio.effect-V3-ndk.so" > "$R/proc/2201/maps"
fpid() { RV4A_ROOT=$R RV4A_PROC=$R/proc $SH -c ". '$MOD/common/aidl_common.sh'; dumpsys() { :; }; rv4a_factory_pid ${1:-}"; }
expect "fallback search without an exe: the first process listed" "$(fpid)" 2201
expect "fallback search with the factory's exe: that process, not one listed before it" \
  "$(fpid /vendor/bin/hw/android.hardware.audio.service-aidl.aoc)" 300
expect "fallback search with an exe nobody runs: the first process listed" "$(fpid /vendor/bin/hw/gone)" 2201
expect "dumpsys --pid still wins over the exe" \
  "$(RV4A_ROOT=$R RV4A_PROC=$R/proc $SH -c ". '$MOD/common/aidl_common.sh'; dumpsys() { echo 2201; }; rv4a_factory_pid /vendor/bin/hw/android.hardware.audio.service-aidl.aoc")" 2201
flib() { RV4A_PROC=$R/proc run "rv4a_factory_with_lib $1"; }
echo "7f03 r-xp 0 0:0 1 /vendor/lib64/soundfx/xlibours.so" >> "$R/proc/2201/maps"
echo "7f03 r-xp 0 0:0 1 /vendor/lib64/soundfx/libours.so" >> "$R/proc/300/maps"
expect "the process with a library loaded: found by its full name" "$(flib libours.so)" 300
echo "7f03 r-xp 0 0:0 1 /vendor/lib64/soundfx/libours.so" >> "$R/proc/2201/maps"
expect "  two of them: the first one listed" "$(flib libours.so)" 2201
expect "  none of them: no answer" "$(flib libnone.so)" ""
sed -i '/libours/d' "$R/proc/300/maps" "$R/proc/2201/maps"
fsure() { RV4A_ROOT=$R RV4A_PROC=$R/proc $SH -c ". '$MOD/common/aidl_common.sh'; dumpsys() { ${1:-:}; }; rv4a_factory_certain"; echo $?; }
expect "two processes to choose from and no dumpsys answer: not certain" "$(fsure)" 1
expect "a dumpsys answer is certain" "$(fsure 'echo 2201')" 0
echo "7f02 r-xp 0 0:0 1 /vendor/lib64/soundfx/libbundleaidl.so" >> "$R/proc/300/maps"
expect "fallback search without an exe: the process with effect libraries loaded" "$(fpid)" 300
expect "the given exe still comes before effect libraries" "$(fpid /vendor/bin/hw/vendor.audio.helper)" 2201
expect "only one of them has effect libraries loaded: still not certain" "$(fsure)" 1
rm -rf "$R/proc/2201"
mv "$R/proc/300" "$R/proc/.300"; mkdir -p "$R/proc/2201"; ln -sfn /vendor/bin/hw/vendor.audio.helper "$R/proc/2201/exe"
echo "7f00 r-xp 0 0:0 1 /vendor/lib64/android.hardware.audio.effect-V2-ndk.so" > "$R/proc/2201/maps"
expect "a lone process without effect libraries: not certain" "$(fsure)" 1
rm -rf "$R/proc/2201"; mv "$R/proc/.300" "$R/proc/300"

# ---------------------------------------------------------------- patching
echo; echo "[3] patching keeps every byte and adds two lines"
for kind in lf crlf mixed nofinal; do
  f="$T/p-$kind.xml"; o="$T/p-$kind.out"
  case $kind in lf) mkcfg "$f" ;; crlf) mkcfg "$f" crlf ;; mixed) mkcfg "$f" mixed ;; nofinal) mkcfg "$f" "" nofinal ;; esac
  run "rv4a_patch '$f' '$o' librv4a_aidl_v3.so"; ok "$kind: patch succeeds" $?
  run "rv4a_validate '$f' '$o' librv4a_aidl_v3.so" >/dev/null; ok "$kind: patched file passes validation" $?
  expect "$kind: exactly two lines added" "$(( $(wc -l < "$o") - $(awk 'END { print NR }' "$f") ))" 2
  run "rv4a_strip '$o'" > "$o.s"; run "rv4a_strip '$f'" > "$f.s"
  cmp -s "$o.s" "$f.s"; ok "$kind: removing our lines gives the original back byte for byte" $?
  if [ $kind = crlf ]; then
    lib_line="$(grep 'name="rv4a_aidl"' "$o")"
    case "$lib_line" in *"$CR") r=0 ;; *) r=1 ;; esac; ok "crlf: our lines end in CRLF like the rest" $r
    expect "crlf: every line still has its CR" "$(grep -c "$CR\$" "$o")" "$(wc -l < "$o")"
  fi
  ln_eff="$(grep -n 'library="rv4a_aidl"' "$o" | cut -d: -f1)"
  ln_open="$(grep -n '^    <effects>' "$o" | cut -d: -f1)"
  [ "$ln_eff" -gt "$ln_open" ]; ok "$kind: the </effects> inside a comment is skipped" $?
done
f="$T/p-lf.xml"; o="$T/p-lf.out"
run "rv4a_patch '$o' '$T/again.out' librv4a_aidl_v3.so"
cmp -s "$o" "$T/again.out"; ok "patching an already patched file gives the same file (update install)" $?
expect "signature ignores our lines" "$(run "rv4a_config_sig '$o'")" "$(run "rv4a_config_sig '$f'")"
printf '<audio_effects_conf><libraries><library name="a" path="a.so"/></libraries><effects></effects></audio_effects_conf>\n' > "$T/min.xml"
run "rv4a_patch '$T/min.xml' '$T/min.out' librv4a_aidl_v3.so"; expect "a one-line config is refused" $? 3
sed 's/0634f220/dead0000/' "$o" > "$T/tamper.out"
run "rv4a_validate '$f' '$T/tamper.out' librv4a_aidl_v3.so" >/dev/null; [ $? != 0 ]; ok "a change to a stock line is caught" $?
grep -v 'library="rv4a_aidl"' "$o" > "$T/half.out"
run "rv4a_validate '$f' '$T/half.out' librv4a_aidl_v3.so" >/dev/null; [ $? != 0 ]; ok "a missing effect line is caught" $?
run "rv4a_minimal_config librv4a_aidl_v3.so" > "$T/minimal.xml"
grep -q 'path="librv4a_aidl_v3.so"' "$T/minimal.xml" && grep -q "type=\"f98765f4" "$T/minimal.xml"; ok "a created config names our library and type" $?

# ---------------------------------------------------------------- installer
echo; echo "[4] the installer, end to end"
INSTUBS="$T/instubs.sh"
cat > "$INSTUBS" <<'EOF'
ui_print() { echo "$*"; }
abort() { echo "$*"; exit 1; }
set_perm() { echo "set_perm $*" >> "$MODPATH/.perms"; }
set_perm_recursive() { :; }
EOF
install_case() {  # install_case <name> <root> <props>; leaves $MP
  MP="$T/mod-$1"; rm -rf "$MP"; mkdir -p "$MP"
  cp -r "$MOD/." "$MP/"
  [ -n "${SEED:-}" ] && cp -r "$SEED/." "$MP/"   # files left over from what was installed before
  for v in 2 3 4; do mkdir -p "$MP/libs/arm64-v8a"; echo "lib v$v" > "$MP/libs/arm64-v8a/librv4a_aidl_v$v.so"; done
  mkdir -p "$T/tmp-$1"
  ( export RV4A_ROOT="$2" RV4A_PROPS="$3" RV4A_PROC="$2/proc" MODPATH="$MP" TMPDIR="$T/tmp-$1" ARCH=arm64 \
           RV4A_FACTORY_PID="$([ "${FPID:-}" = search ] || echo "${FPID:-100}")" NO_FACTORY="${NO_FACTORY:-}" HIDL="${HIDL:-}" BINDER_V="${BINDER_V:-}" \
           KSU="${KSU:-}" KSU_VER="${KSU_VER:-}" KSU_LATE_LOAD="${KSU_LATE_LOAD:-}"
    $SH -c ". '$MOD/common/aidl_common.sh'; . '$STUB'; . '$INSTUBS'; . '$MP/customize.sh'" ) > "$T/install-$1.log" 2>&1
}
refused() {  # refused <label> <case> <root> <props> <message fragment>
  install_case "$2" "$3" "$4"; rc=$?
  grep -q "$5" "$T/install-$2.log"; m=$?
  [ $rc != 0 ] && [ $m = 0 ] && [ ! -d "$MP/system" ] && [ ! -d "$MP/configs" ]; ok "$1" $?
  [ $rc != 0 ] && [ $m = 0 ] || sed 's/^/        | /' "$T/install-$2.log"
}

# A Nothing Phone 3 like device: Qualcomm, effect HAL V2, a CRLF config in its
# sku folder and a plain one in /vendor/etc.
R="$T/d1"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 2
mkcfg "$R/vendor/etc/audio/sku_tuna/audio_effects_config.xml" crlf; mkcfg "$R/vendor/etc/audio_effects_config.xml"
mkfactory "$R" /vendor/bin/hw/audiohalservice.qti 2
props "$T/d1.props" nothing/metroid:15/AP3A/1:user/release-keys tuna
BINDER_V=2 install_case ok "$R" "$T/d1.props"; rc=$?
ok "Qualcomm V2 phone installs" $rc
[ $rc = 0 ] || sed 's/^/        | /' "$T/install-ok.log"
for c in /vendor/etc/audio/sku_tuna/audio_effects_config.xml /vendor/etc/audio_effects_config.xml; do
  [ -f "$MP/configs$c" ]; ok "a patched copy of $c" $?
  run "rv4a_validate '$R$c' '$MP/configs$c' librv4a_aidl_v2.so" >/dev/null; ok "  validates against the stock file" $?
done
[ ! -d "$MP/system/vendor/etc" ]; ok "configs are not left for the manager to mount" $?
expect "only the V2 library is installed" "$(ls "$MP/system/vendor/lib64/soundfx")" librv4a_aidl_v2.so
[ ! -d "$MP/libs" ]; ok "the other builds are removed" $?
expect "install.prop: V2 from the factory's answer" "$(sed -n 's/^hal_version=//p;s/^version_source=//p' "$MP/install.prop" | tr '\n' ' ')" "2 binder "
expect "install.prop: two configs, the sku one primary" "$(sed -n 's/^configs=//p;s/^primary=//p' "$MP/install.prop" | tr '\n' ' ')" "/vendor/etc/audio/sku_tuna/audio_effects_config.xml 2 "
grep -q "vendor_file:s0" "$MP/.perms" && grep -q "vendor_configs_file:s0" "$MP/.perms"; ok "library and configs get vendor labels" $?
grep -q "with CRLF" "$T/install-ok.log"; ok "it says which copy uses CRLF" $?

R="$T/d1"
BINDER_V=2 FPID=none install_case manifest4 "$R" "$T/d1.props"
expect "no process found: binder answer still used" "$(sed -n 's/^hal_version=//p' "$MP/install.prop")" 2
mkvintf "$R/vendor/etc/vintf/manifest.xml" 4
BINDER_V=2 install_case disagree "$R" "$T/d1.props"; rc=$?
[ $rc = 0 ] && grep -q "going by what the factory runs" "$T/install-disagree.log" && [ "$(sed -n 's/^hal_version=//p' "$MP/install.prop")" = 2 ]
ok "manifest says V4, the factory runs V2: V2, with a note" $?
mkvintf "$R/vendor/etc/vintf/manifest.xml" 2
BINDER_V=3 refused "factory answers V3 but loads V2: refused" conflict "$R" "$T/d1.props" "disagrees with itself"
mkfactory "$R" /vendor/bin/hw/audiohalservice.qti "2 3"
refused "two interface libraries and no answer: refused" twolibs "$R" "$T/d1.props" "several interface versions"
mkfactory "$R" /vendor/bin/hw/audiohalservice.qti ""; mkvintf "$R/vendor/etc/vintf/manifest.xml" 3
install_case static "$R" "$T/d1.props"
grep -q "interface library it has loaded: none (linked in)" "$T/install-static.log"
ok "linked statically: the log says so" $?
expect "linked statically, no answer: the manifest's V3" "$(sed -n 's/^hal_version=//p;s/^version_source=//p' "$MP/install.prop" | tr '\n' ' ')" "3 manifest "
mkfactory "$R" /vendor/bin/hw/audiohalservice.qti 2; mkvintf "$R/vendor/etc/vintf/manifest.xml" 2
expect "install.prop: the factory's exe" "$(sed -n 's/^factory_exe=//p' "$T/mod-ok/install.prop")" /vendor/bin/hw/audiohalservice.qti
# No dumpsys --pid, and a vendor helper maps the interface library as well.
mkdir -p "$R/proc/2201"; ln -sfn /vendor/bin/hw/vendor.audio.helper "$R/proc/2201/exe"
echo "7f00 r-xp 0 0:0 1 /vendor/lib64/android.hardware.audio.effect-V2-ndk.so" > "$R/proc/2201/maps"
BINDER_V=2 FPID=search install_case guess "$R" "$T/d1.props"; rc=$?
[ $rc = 0 ] && grep -q "pid 2201, /vendor/bin/hw/vendor.audio.helper" "$T/install-guess.log" &&
  grep -q "pid 100, /vendor/bin/hw/audiohalservice.qti" "$T/install-guess.log"
ok "factory not certain: every process it could be is listed" $?
[ $rc = 0 ] || sed 's/^/        | /' "$T/install-guess.log"
expect "  and install.prop keeps no exe for the boot scripts" "$(sed -n 's/^factory_exe=//p' "$MP/install.prop")" ""
echo "7f02 r-xp 0 0:0 1 /vendor/lib64/soundfx/libqcompostprocbundle.so" >> "$R/proc/100/maps"
BINDER_V=2 FPID=search install_case guessfx "$R" "$T/d1.props"
expect "the only one with effect libraries loaded is still a guess: no exe kept" "$(sed -n 's/^factory_exe=//p' "$MP/install.prop")" ""
grep -q "dumpsys could not name it" "$T/install-guessfx.log"; ok "  and every process it could be is listed" $?
# The guess is the helper, listed first, and it loads an older interface library.
mkfactory "$R" /vendor/bin/hw/audiohalservice.qti 3; rm -rf "$R/proc/300"; mv "$R/proc/100" "$R/proc/300"
mkvintf "$R/vendor/etc/vintf/manifest.xml" 3
BINDER_V=3 FPID=search install_case ndkmix "$R" "$T/d1.props"; rc=$?
expect "the processes load different interface libraries: the factory's answer decides"   "$(sed -n 's/^hal_version=//p;s/^version_source=//p' "$MP/install.prop" | tr '
' ' ')" "3 binder "
[ $rc = 0 ] || sed 's/^/        | /' "$T/install-ndkmix.log"
grep -q "interface library it has loaded: not used (the factory is a guess)" "$T/install-ndkmix.log"
ok "  and the log says the interface libraries were not used" $?
expect "  and install.prop names no interface library" "$(sed -n 's/^factory_ndk=//p' "$MP/install.prop")" ""
FPID=search install_case ndkmixvv "$R" "$T/d1.props"
expect "  with no answer either, the manifest decides"   "$(sed -n 's/^hal_version=//p;s/^version_source=//p' "$MP/install.prop" | tr '
' ' ')" "3 manifest "
echo "7f00 r-xp 0 0:0 1 /vendor/lib64/android.hardware.audio.effect-V3-ndk.so" > "$R/proc/2201/maps"
BINDER_V=3 FPID=search install_case ndksame "$R" "$T/d1.props"
expect "every process loads the same one: it is recorded" "$(sed -n 's/^factory_ndk=//p' "$MP/install.prop")" 3
# A factory that links its interface code statically is not in the search,
# and a helper with an older interface library is then the only process there.
rm -rf "$R/proc/300"; mkfactory "$R" /vendor/bin/hw/audiohalservice.qti ""
echo "7f00 r-xp 0 0:0 1 /vendor/lib64/android.hardware.audio.effect-V2-ndk.so" > "$R/proc/2201/maps"
BINDER_V=3 FPID=search install_case lonehelper "$R" "$T/d1.props"; rc=$?
expect "linked statically, a helper the only process found: the factory's answer decides" \
  "$(sed -n 's/^hal_version=//p;s/^version_source=//p' "$MP/install.prop" | tr '\n' ' ')" "3 binder "
[ $rc = 0 ] || sed 's/^/        | /' "$T/install-lonehelper.log"
grep -q "interface library it has loaded: not used (the factory is a guess)" "$T/install-lonehelper.log"
ok "  and the log says the helper's interface library was not used" $?
expect "  and install.prop keeps neither its exe nor its interface library" \
  "$(sed -n 's/^factory_exe=/e:/p;s/^factory_ndk=/n:/p' "$MP/install.prop" | tr '\n' ' ')" "e: n: "
FPID=search install_case lonehelpervv "$R" "$T/d1.props"
expect "  with no answer either, the manifest decides" \
  "$(sed -n 's/^hal_version=//p;s/^version_source=//p' "$MP/install.prop" | tr '\n' ' ')" "3 manifest "
# The manifest says V2, as the helper's library does, but the factory answers
# V3: the guess agrees with the manifest and must still not veto the answer.
mkvintf "$R/vendor/etc/vintf/manifest.xml" 2
BINDER_V=3 FPID=search install_case lonehelpermf "$R" "$T/d1.props"; rc=$?
expect "  a guess that agrees with the manifest but not with the factory's answer: the answer decides" \
  "$(sed -n 's/^hal_version=//p;s/^version_source=//p' "$MP/install.prop" | tr '\n' ' ')" "3 binder "
[ $rc = 0 ] || sed 's/^/        | /' "$T/install-lonehelpermf.log"
FPID=search install_case lonehelpermfvv "$R" "$T/d1.props"
expect "  and with no answer, the guess that agrees with the manifest is used" \
  "$(sed -n 's/^hal_version=//p;s/^version_source=//p' "$MP/install.prop" | tr '\n' ' ')" "2 mapped "
# With effect libraries loaded the helper is still a guess, so its interface
# library cannot veto the factory's answer.
echo "7f02 r-xp 0 0:0 1 /vendor/lib64/soundfx/libhelperfx.so" >> "$R/proc/2201/maps"
mkvintf "$R/vendor/etc/vintf/manifest.xml" 3
BINDER_V=3 FPID=search install_case lonehelperfx "$R" "$T/d1.props"; rc=$?
expect "  a lone helper with effect libraries loaded is a guess too: the answer decides" \
  "$(sed -n 's/^hal_version=//p;s/^version_source=//p;s/^factory_exe=/e:/p' "$MP/install.prop" | tr '\n' ' ')" "3 binder e: "
[ $rc = 0 ] || sed 's/^/        | /' "$T/install-lonehelperfx.log"
# No answer, and the manifests name no single version: the guess alone is
# not enough to go by.
mkvintf "$R/vendor/etc/vintf/manifest.xml" 2 hidl
FPID=search refused "  no answer and no manifest version: the guess is not used, refused" lonehelpernovv "$R" "$T/d1.props" \
  "the factory gave no answer and the manifests name no single version"
grep -q "do not agree with it" "$T/install-lonehelpernovv.log"; [ $? != 0 ]; ok "  without saying the manifests disagree" $?
mkvintf "$R/vendor/etc/vintf/manifest.xml" 2; mkvintf "$R/vendor/etc/vintf/manifest/extra.xml" 3
FPID=search refused "  manifests that name two versions: the same" lonehelpertwovv "$R" "$T/d1.props" \
  "the manifests name no single version"
rm -f "$R/vendor/etc/vintf/manifest/extra.xml"
rm -rf "$R/proc/2201" "$R/proc/300"; mkfactory "$R" /vendor/bin/hw/audiohalservice.qti 2; mkvintf "$R/vendor/etc/vintf/manifest.xml" 2

# The factory runs from an APEX with its own config, and the guess is a helper.
R="$T/d1a"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 2; mkcfg "$R/vendor/etc/audio_effects_config.xml"
AX=/apex/com.android.hardware.audio
mkcfg "$R$AX/etc/audio_effects_config.xml"
mkfactory "$R" $AX/bin/hw/android.hardware.audio.service-aidl.example 2; mv "$R/proc/100" "$R/proc/300"
mkdir -p "$R/proc/2201"; ln -sfn /vendor/bin/hw/vendor.audio.helper "$R/proc/2201/exe"
echo "7f00 r-xp 0 0:0 1 /vendor/lib64/android.hardware.audio.effect-V2-ndk.so" > "$R/proc/2201/maps"
BINDER_V=2 FPID=search install_case apexguess "$R" "$T/d1.props"; rc=$?
[ $rc = 0 ] && [ -f "$MP/configs$AX/etc/audio_effects_config.xml" ] && [ -f "$MP/configs/vendor/etc/audio_effects_config.xml" ]
ok "factory not certain: the APEX config of every process it could be is patched" $?
[ $rc = 0 ] || sed 's/^/        | /' "$T/install-apexguess.log"
expect "  and AOSP's order makes the APEX one primary" "$(sed -n 's/^primary=//p' "$MP/install.prop")" $AX/etc/audio_effects_config.xml
R="$T/d1"

R="$T/d2"; mkvintf "$R/vendor/etc/vintf/manifest.xml" none; mkcfg "$R/vendor/etc/audio_effects_config.xml"; mkfactory "$R" /vendor/bin/hw/x ""
refused "Android 14 vendor (V1) is refused" v1 "$R" "$T/d1.props" "Android 14 vendors"
R="$T/d3"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 5; mkcfg "$R/vendor/etc/audio_effects_config.xml"; mkfactory "$R" /vendor/bin/hw/x ""
refused "an unknown newer version is refused" v5 "$R" "$T/d1.props" "newer than this build"
R="$T/d4"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 3; mkcfg "$R/vendor/etc/audio_effects_config.xml"; mkfactory "$R" /vendor/bin/hw/x ""
mkdir -p "$R/data/adb/modules/ainur_jamesdsp"
refused "stock JamesDSP installed is refused" jdsp "$R" "$T/d1.props" "ainur_jamesdsp"
rm -rf "$R/data/adb/modules/ainur_jamesdsp"; mkdir -p "$R/data/adb/modules/rv4a_engine"; touch "$R/data/adb/modules/rv4a_engine/remove"
install_case removed "$R" "$T/d1.props"; ok "a conflicting module already marked for removal does not block" $?
mkdir -p "$R/data/adb/modules/aml"
refused "AML installed is refused (not supported yet)" aml "$R" "$T/d1.props" "Audio Modification Library"
rm -rf "$R/data/adb/modules"
mkdir -p "$R/data/adb/modules/dolby/system/vendor/etc"; cp "$R/vendor/etc/audio_effects_config.xml" "$R/data/adb/modules/dolby/system/vendor/etc/"
refused "another module shipping the same config is refused, by name" other "$R" "$T/d1.props" "Another module also replaces /vendor/etc/audio_effects_config.xml: dolby"
rm -rf "$R/data/adb/modules"
echo "40 30 0:1 /dsp/audio_effects_config.xml /vendor/etc/audio_effects_config.xml rw - ext4 /dev/x rw" > "$R/proc/1/mountinfo"
refused "a config someone else mounted over is refused" mounted "$R" "$T/d1.props" "already replaced by a mount"
: > "$R/proc/1/mountinfo"
R="$T/d5"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 4; mkdir -p "$R/vendor/etc"; mkfactory "$R" /vendor/bin/hw/x ""
sed 's|</libraries>|    <library name="jdsp" path="libjamesdsp.so"/>\n    </libraries>|; s|</effects>|    <effect name="jamesdsp" library="jdsp" uuid="f27317f4-c984-4de6-9a90-545759495bf2"/>\n    </effects>|' "$T/p-lf.xml" > "$R/vendor/etc/audio_effects_config.xml"
refused "a config that already lists our uuid is refused" uuid "$R" "$T/d1.props" "already lists this effect"
R="$T/d7"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 4; mkdir -p "$R/vendor/etc"; cp "$T/min.xml" "$R/vendor/etc/audio_effects_config.xml"; mkfactory "$R" /vendor/bin/hw/x ""
refused "an unusual layout is refused" minified "$R" "$T/d1.props" "laid out"
R="$T/d10"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 4; mkfactory "$R" /vendor/bin/hw/x ""
mkdir -p "$R/vendor/odm/etc"; ln -s vendor/odm "$R/odm"; cp "$T/min.xml" "$R/vendor/odm/etc/audio_effects_config.xml"
mkcfg "$R/vendor/etc/audio_effects_config.xml"
expect "primary through the /odm link is named by its real path" \
  "$(RV4A_ROOT=$R RV4A_PROPS=$T/d1.props run 'rv4a_primary_config ""')" /vendor/odm/etc/audio_effects_config.xml
refused "an unusual layout in the primary behind /odm is refused, not skipped" odmlink "$R" "$T/d1.props" "laid out"
R="$T/d8"; mkcfg "$R/vendor/etc/audio_effects_config.xml"; mkfactory "$R" /vendor/bin/hw/x ""
refused "no version from anywhere is refused" noversion "$R" "$T/d1.props" "Could not tell"
NO_FACTORY=1 HIDL=1 refused "an HIDL phone is sent to the normal module" hidl "$T/d1" "$T/d1.props" "older (HIDL)"
NO_FACTORY=1 refused "no effect HAL at all is refused" nohal "$T/d1" "$T/d1.props" "No audio effect HAL"
KSU=true KSU_LATE_LOAD=1 BINDER_V=2 install_case late "$T/d1" "$T/d1.props"; rc=$?
[ $rc = 0 ] && [ -f "$MP/.late_load" ] && grep -q "Root loads after boot" "$T/install-late.log"
ok "late-load root installs, marked for a restart once mounted" $?
BINDER_V=2 install_case notlate "$T/d1" "$T/d1.props"; [ ! -f "$MP/.late_load" ]; ok "root at boot leaves no late-load marker" $?
KSU=true KSU_VER=v3.0.1 BINDER_V=2 refused "KernelSU 3 without a metamodule is refused" ksu3 "$T/d1" "$T/d1.props" "metamodule"
mkdir -p "$T/d1/data/adb/metamodule"
KSU=true KSU_VER=v3.0.1 BINDER_V=2 install_case ksu3meta "$T/d1" "$T/d1.props"; ok "KernelSU 3 with a metamodule installs" $?
rm -rf "$T/d1/data/adb/metamodule"
KSU=true KSU_VER=v1.0.5 BINDER_V=2 install_case ksu1 "$T/d1" "$T/d1.props"; rc=$?
[ $rc = 0 ] && grep -q "no KernelSU metamodule found" "$T/install-ksu1.log"; ok "older KernelSU without one installs, with a note" $?

# Samsung Exynos on AIDL: the factory in a vendor APEX names a _sec config.
R="$T/d9"; mkvintf "$R/vendor/etc/vintf/manifest.xml" 2
mkfactory "$R" /apex/com.android.hardware.audio.exynos/bin/hw/android.hardware.audio.service-aidl.exynos 2 "audio_effects_config_sec.xml"
mkcfg "$R/vendor/etc/audio_effects_config.xml"; mkcfg "$R/vendor/etc/audio_effects_config_sec.xml" mixed
install_case samsung "$R" "$T/d1.props"; rc=$?
[ $rc = 0 ] && [ -f "$MP/configs/vendor/etc/audio_effects_config.xml" ] && [ -f "$MP/configs/vendor/etc/audio_effects_config_sec.xml" ]
ok "Samsung: the plain and the _sec config are both patched" $?
run "rv4a_validate '$R/vendor/etc/audio_effects_config_sec.xml' '$MP/configs/vendor/etc/audio_effects_config_sec.xml' librv4a_aidl_v2.so" >/dev/null
ok "  the mixed line ending _sec copy validates" $?

# Pixel: no config anywhere, the factory has the path built in.
R="$T/d6"; mkvintf "$R/apex/com.google.pixel.audio.hal/etc/vintf/audio.xml" 3
mkfactory "$R" /vendor/bin/hw/android.hardware.audio.service-aidl.aoc 3 "/vendor/etc/audio_effects_config.xml"
mkdir -p "$R/vendor/etc"
refused "Pixel without the opt-in is refused, with how to opt in" pixel "$R" "$T/d1.props" "rv4a-aidl-pixel"
mkdir -p "$R/data/local/tmp"; touch "$R/data/local/tmp/rv4a-aidl-pixel"
install_case pixelok "$R" "$T/d1.props"; rc=$?
[ $rc = 0 ] && [ -f "$MP/system/vendor/etc/audio_effects_config.xml" ] && [ ! -d "$MP/configs" ] &&
  grep -q '^create=1' "$MP/install.prop" && grep -q 'path="librv4a_aidl_v3.so"' "$MP/system/vendor/etc/audio_effects_config.xml"
ok "Pixel with the opt-in: a V3 config is created for the manager to mount" $?

# ---------------------------------------------------------------- boot checks
echo; echo "[5] boot watchdog, drift checks and mounting"
R="$T/d1"; props "$T/b.props" nothing/metroid:15/AP3A/1:user/release-keys tuna
fresh() { mkfactory "$R" /vendor/bin/hw/audiohalservice.qti 2; BINDER_V=2 install_case boot "$R" "$T/b.props" >/dev/null; B="$MP"; CF="$B/configs"; }
boot() { ( export RV4A_ROOT="$R" RV4A_PROPS="$T/b.props" RV4A_PROC="$R/proc" KSU="${KSU:-}" MOUNTS="$T/mounts"
           $SH -c ". '$MOD/common/aidl_common.sh'; . '$STUB'; rv4a_boot_check '$B'; rv4a_mount_stage '$B' post-fs-data" ); }
postmount() { ( export RV4A_ROOT="$R" RV4A_PROPS="$T/b.props" RV4A_PROC="$R/proc" KSU="${KSU:-}" MOUNTS="$T/mounts"
           $SH -c ". '$MOD/common/aidl_common.sh'; . '$STUB'; rv4a_mount_stage '$B' post-mount" ); }
rm -f "$T/mounts"; fresh; boot
grep -q "^ok: V2" "$B/boot.log"; ok "clean boot passes every check" $?
[ -f "$B/.boot_incomplete" ]; ok "boot marker set for service.sh to clear" $?
expect "Magisk: both copies mounted in post-fs-data" "$(grep -c "mount -o bind $B/configs" "$T/mounts")" 2
rm -f "$T/mounts"; KSU=true boot
[ ! -f "$T/mounts" ]; ok "KernelSU: nothing mounted in post-fs-data" $?
KSU=true postmount
[ ! -f "$T/mounts" ] && grep -q "did not mount the library" "$B/status"; ok "KernelSU: library not visible after the manager's mount: nothing mounted, status says why" $?
mkdir -p "$R/vendor/lib64/soundfx"; cp "$B/system/vendor/lib64/soundfx/librv4a_aidl_v2.so" "$R/vendor/lib64/soundfx/"
KSU=true postmount
expect "KernelSU: library visible: both copies mounted in post-mount" "$(grep -c "mount -o bind" "$T/mounts")" 2
rm -f "$T/mounts"; cp "$R/vendor/etc/audio_effects_config.xml" "$T/keep.xml"
sed -i 's|bundle"|bundle2"|' "$R/vendor/etc/audio_effects_config.xml"; KSU=true postmount
[ ! -f "$T/mounts" ] && grep -q "replaced by something else" "$B/status"; ok "a config another module replaced at boot is not covered" $?
cp "$T/keep.xml" "$R/vendor/etc/audio_effects_config.xml"; rm -rf "$R/vendor/lib64"
rm -f "$B/.boot_incomplete"; fresh; boot >/dev/null
boot; grep -q "strike 1" "$B/boot.log" && [ -d "$CF" ]; ok "one unfinished boot is a strike, nothing more" $?
boot; [ -f "$B/disable" ] && [ -d "$B/configs.disabled" ] && [ ! -d "$CF" ]; ok "two unfinished boots: module disabled, configs set aside" $?
grep -q "^description=.*switched off after 2 boots" "$B/module.prop"; ok "the manager shows why" $?
rm -f "$B/disable"; boot; [ -d "$CF" ] && grep -q "restored" "$B/boot.log"; ok "re-enabled: configs put back on the next boot" $?
[ -f "$B/boot.log.1" ]; ok "previous boot's log kept as boot.log.1" $?
# Root loaded after boot, or a second time in one boot: post-fs-data runs
# with sys.boot_completed=1 already.
rm -f "$B/.boot_incomplete" "$B/.boot_strikes"; boot >/dev/null
cp "$T/b.props" "$T/b.keep"; printf 'sys.boot_completed=1\n' >> "$T/b.props"
boot; boot
! grep -q "strike" "$B/boot.log" && grep -q "completed already" "$B/boot.log" && [ ! -f "$B/disable" ] && [ -d "$CF" ] &&
  [ -f "$B/.boot_incomplete" ] && [ ! -f "$B/.boot_strikes" ]
ok "boot already completed: the marker of an earlier run in this boot is no strike, and is left for service.sh" $?
rm -f "$B/.boot_incomplete"; boot; [ ! -f "$B/.boot_incomplete" ] && grep -q "^ok: V2" "$B/boot.log"
ok "boot already completed: no marker is set, the other checks still run" $?
cp "$T/b.keep" "$T/b.props"; rm -f "$B/.boot_incomplete" "$B/.boot_strikes"
fresh; props "$T/b.props" nothing/metroid:16/BP1A/2:user/release-keys tuna; boot
[ -d "$B/configs.rejected" ] && [ ! -d "$CF" ] && grep -q "vendor build changed" "$B/boot.log"; ok "system update: configs set aside for good" $?
boot; [ ! -d "$CF" ]; ok "set-aside configs are never restored automatically" $?
props "$T/b.props" nothing/metroid:15/AP3A/1:user/release-keys tuna
fresh; mkvintf "$R/vendor/etc/vintf/manifest.xml" 3; boot
[ -d "$B/configs.rejected" ] && grep -q "V2 -> V3" "$B/boot.log"; ok "declared effect HAL version changed: configs set aside" $?
mkvintf "$R/vendor/etc/vintf/manifest.xml" 2
fresh; cp "$R/vendor/etc/audio/sku_tuna/audio_effects_config.xml" "$T/keep.xml"
sed -i "s|bassboost\"|bassboost2\"|" "$R/vendor/etc/audio/sku_tuna/audio_effects_config.xml"; boot
[ -d "$B/configs.rejected" ] && grep -q "differs" "$B/boot.log"; ok "a stock config changed: configs set aside" $?
cp "$T/keep.xml" "$R/vendor/etc/audio/sku_tuna/audio_effects_config.xml"
# An overlay's root does not say which module is behind it; its options do.
MI="$T/mi"; mkdir -p "$MI/self"
printf '%s\n' "9 8 0:4 / /vendor ro - overlay KSU ro,lowerdir=/data/adb/modules/dolby_mod/system/vendor:/data/adb/modules/rv4a_engine_aidl/system/vendor:/data/adb/modules/dolby_mod/vendor:/vendor" \
  "10 8 0:5 / /vendor/etc rw - overlay overlay rw,lowerdir=/vendor/etc" \
  "11 8 0:6 /adb/modules/other/system/vendor/etc/audio /vendor/etc/audio ro - ext4 /dev/x rw" > "$MI/self/mountinfo"
expect "mounts over a config: an overlay names its modules, once each" \
  "$(RV4A_PROC=$MI run 'rv4a_mounts_over /vendor/etc/audio/x.xml' | tr '\n' ';')" \
  "/vendor / overlay KSU (modules: dolby_mod rv4a_engine_aidl);/vendor/etc / overlay overlay (lowerdir=/vendor/etc);/vendor/etc/audio /adb/modules/other/system/vendor/etc/audio ext4 /dev/x;"
# A metamodule keeps module files in its own image, and on an update the
# configs are read through the older copy of this module, still mounted.
printf '%s\n' "9 8 0:4 / /vendor ro - overlay KSU ro,lowerdir=/data/adb/metamodule/mnt/dolby_mod/system/vendor:/vendor" \
  "10 8 0:5 / /vendor/etc ro - overlay KSU ro,lowerdir=/mnt/img/a/system/vendor/etc:/vendor/etc,upperdir=/u" \
  "11 8 0:6 /adb/modules/rv4a_engine_aidl/configs/vendor/etc/audio/x.xml /vendor/etc/audio/x.xml ro - ext4 /dev/x rw" > "$MI/self/mountinfo"
expect "  a metamodule's image names its modules, a bare overlay its lowerdir, our own mount is marked" \
  "$(RV4A_PROC=$MI run 'rv4a_mounts_over /vendor/etc/audio/x.xml' | tr '\n' ';')" \
  "/vendor / overlay KSU (modules: dolby_mod);/vendor/etc / overlay KSU (lowerdir=/mnt/img/a/system/vendor/etc:/vendor/etc);/vendor/etc/audio/x.xml /adb/modules/rv4a_engine_aidl/configs/vendor/etc/audio/x.xml ext4 /dev/x (this module);"
# How a line that differs is shown: far to the right, by trailing spaces only,
# by a tab.
DR="$T/drift"; DM="$T/drift-mod"
drift() {  # drift <line at install> <line seen now>
  rm -rf "$DR" "$DM"; mkdir -p "$DR/vendor/etc" "$DM/configs/vendor/etc"
  printf '<a/>\n%s\n' "$1" > "$DM/configs/vendor/etc/x.xml"; printf '<a/>\n%s\n' "$2" > "$DR/vendor/etc/x.xml"
  RV4A_ROOT=$DR RV4A_PROC=$DR/proc run "rv4a_config_drift '$DM' 1 /vendor/etc/x.xml"
}
z="$(printf '%0320d' 0)"; out="$(drift "<!-- $z a -->" "<!-- $z b -->")"
echo "$out" | grep -q "^    at install: (from column 287) \[0\{39\} a -->\]$" &&
  echo "$out" | grep -q "^    seen now:   (from column 287) \[0\{39\} b -->\]$" &&
  echo "$out" | grep -q "^    first differing character: column 327, in lines of 331 and 331 characters$"
ok "a line that differs past column 300: shown from a little before the difference, with its column" $?
out="$(drift '<b attr="1"/>' '<b attr="1"/> ')"
echo "$out" | grep -q '^    at install: \[<b attr="1"/>\]$' && echo "$out" | grep -q '^    seen now:   \[<b attr="1"/> \]$' &&
  echo "$out" | grep -q "column 14, in lines of 13 and 14 characters$"
ok "  a trailing space shows" $?
out="$(drift "$(printf '\t<b/>')" '    <b/>')"
echo "$out" | grep -q '^    at install: \[<TAB><b/>\]$' && echo "$out" | grep -q '^    seen now:   \[    <b/>\]$'
ok "  a tab shows as <TAB>" $?
# What the boot check tells about a config that changed. A folder above one
# is mounted over at install time, and at boot another module's copy is
# mounted over the file itself.
SKU=/vendor/etc/audio/sku_tuna/audio_effects_config.xml; VC=/vendor/etc/audio_effects_config.xml
mkfactory "$R" /vendor/bin/hw/audiohalservice.qti 2
printf '8 1 0:3 / /vendor/etc/audio rw - tmpfs tmpfs rw\n' > "$R/proc/1/mountinfo"
BINDER_V=2 install_case boot "$R" "$T/b.props" >/dev/null; B="$MP"; CF="$B/configs"
grep -q "^mounts_1=/vendor/etc/audio / tmpfs tmpfs$" "$B/install.prop" && grep -q "^mounts_2=$" "$B/install.prop"
ok "the install keeps what is mounted over each config" $?
mkdir -p "$B/seen"; touch "$B/seen/config_9.txt"
sed -i "s|bassboost\"|bassboost2\"|" "$R$SKU"
printf '8 1 0:3 / /vendor/etc/audio rw - tmpfs tmpfs rw\n9 8 0:4 /adb/modules/other/system%s %s ro - overlay KSU ro\n' \
  "$SKU" "$SKU" > "$R/proc/1/mountinfo"
boot
[ -d "$B/configs.rejected" ] && grep -q "for safety (the stock config changed)" "$B/status"; ok "a stock config changed: the stop is the same" $?
n="$(sed -n 's/^  first difference at line \([0-9]*\):$/\1/p' "$B/boot.log")"
[ -n "$n" ] && [ "$(grep -v rv4a_aidl "$CF.rejected$SKU" | sed -n "${n}p" | grep -c 'bassboost"')" = 1 ] &&
  grep -q "^    at install: .*bassboost\"" "$B/boot.log" && grep -q "^    seen now:   .*bassboost2\"" "$B/boot.log"
ok "boot.log: the first line that differs, as at install and as seen now (got line '$n')" $?
s1="$(wc -c < "$R$SKU" | tr -d ' ')"; s2="$(grep -v rv4a_aidl "$R$SKU" | wc -c | tr -d ' ')"; s3="$(grep -v rv4a_aidl "$CF.rejected$SKU" | wc -c | tr -d ' ')"
grep -q "^  size: $s1 bytes now, $s2 without our lines, $s3 at install$" "$B/boot.log"; ok "boot.log: the sizes" $?
grep -q "^  a mount point now: yes$" "$B/boot.log" &&
  grep -q "^    $SKU /adb/modules/other/system$SKU overlay KSU$" "$B/boot.log" &&
  grep -q "^    /vendor/etc/audio / tmpfs tmpfs$" "$B/boot.log" &&
  grep -q "^  mounted there at install: /vendor/etc/audio / tmpfs tmpfs$" "$B/boot.log"
ok "boot.log: what is mounted over it and its folder, now and at install" $?
grep -v rv4a_aidl "$R$SKU" | cmp -s - "$B/seen/config_1.xml" && grep -q "^first difference at line $n:" "$B/seen/config_1.txt"
ok "the file as seen at boot is kept in seen/, with the same lines" $?
[ ! -e "$B/seen/config_9.txt" ] && [ -z "$(ls -A "$B/seen" | grep -v '^config_1\.')" ] && ! grep -q "differs as well" "$B/boot.log"
ok "  nothing else in seen/: an older report and the work file are gone, the other config is the same" $?
# Both differ: the second only by its line endings.
cp "$T/keep.xml" "$R$SKU"; fresh; sed -i "s|bassboost\"|bassboost2\"|" "$R$SKU"; cp "$R$VC" "$T/keep2.xml"; sed -i 's/$/\r/' "$R$VC"; boot
grep -q "^$VC differs as well$" "$B/boot.log" && [ -f "$B/seen/config_2.xml" ] &&
  grep -q "^    seen now:   .*<CR>\]$" "$B/boot.log" && grep -q "^  a mount point now: no$" "$B/boot.log"
ok "a second config that differs is reported too, a CR shown as such" $?
grep -q "^mounted there at install: nothing$" "$B/seen/config_2.txt"; ok "  nothing mounted over it at install: said so" $?
# The diagnostics show what was kept.
sed "s|^MOD=.*|MOD='$B'|" "$MOD/rv4a-aidl-diag.sh" > "$T/diag.sh"
mkdir -p "$T/diagbin"   # the phone's own commands answer nothing here
for c in service dumpsys logcat getprop lshal pidof cmd dmesg ksud apd magisk getenforce; do
  printf '#!/bin/sh\nexit 0\n' > "$T/diagbin/$c"; chmod +x "$T/diagbin/$c"
done
( cd "$T" && PATH="$T/diagbin:$PATH" $SH "$T/diag.sh" "$T/diag.txt" ) >/dev/null 2>&1
grep -q "^--- seen at boot: config_1.txt$" "$T/diag.txt" && grep -q "^--- seen at boot: config_2.txt$" "$T/diag.txt" &&
  grep -q "^Stock configs that differed at boot: $SKU $VC $" "$T/diag.txt" &&
  grep -q "^$n: \[.*bassboost2\".*\]$" "$T/diag.txt" && grep -q "^$n: \[.*bassboost\".*\]$" "$T/diag.txt" &&
  grep -q "^lines .* of our copy in configs.rejected:$" "$T/diag.txt"
ok "rv4a-aidl-diag.sh shows the reports and the lines around each difference" $?
cp "$T/keep.xml" "$R$SKU"; cp "$T/keep2.xml" "$R$VC"
# The first differs and the second is gone.
fresh; sed -i "s|bassboost\"|bassboost2\"|" "$R$SKU"; rm -f "$R$VC"; boot
grep -q "^$VC is gone as well$" "$B/boot.log" && [ -d "$B/configs.rejected" ]; ok "a later config that is gone is reported too" $?
cp "$T/keep.xml" "$R$SKU"; cp "$T/keep2.xml" "$R$VC"
# An install made before the mounts were kept.
fresh; sed -i '/^mounts_/d' "$B/install.prop"; sed -i "s|bassboost\"|bassboost2\"|" "$R$SKU"; boot
grep -q "^  mounted there at install: not recorded by this install$" "$B/boot.log"; ok "an install with no mounts kept: said so" $?
cp "$T/keep.xml" "$R$SKU"
# The same lines, only the checksum kept at install is another.
fresh; sed -i 's/^sig_1=.*/sig_1=0000/' "$B/install.prop"; boot
grep -q "^  the lines match what was installed; only the checksum differs" "$B/boot.log"; ok "the same lines with another checksum: said so" $?
S="$T/seed"; rm -rf "$S"; mkdir -p "$S/seen"; touch "$S/seen/config_1.txt"
SEED="$S" BINDER_V=2 install_case reseed "$R" "$T/b.props"; [ $? = 0 ] && [ ! -d "$MP/seen" ]
ok "a reinstall clears the reports" $?
fresh; mkdir -p "$B/seen"; boot; [ ! -d "$B/seen" ] && grep -q "^ok: V2" "$B/boot.log"; ok "a boot that passes leaves no report" $?
fresh; printf '<!-- extra -->\n' >> "$CF/vendor/etc/audio_effects_config.xml"; boot
[ -d "$B/configs.rejected" ] && grep -q "failed validation" "$B/boot.log"; ok "a damaged config copy: configs set aside" $?
fresh; rm -f "$B/system/vendor/lib64/soundfx/librv4a_aidl_v2.so"; boot
[ -d "$B/configs.rejected" ]; ok "a missing library: configs set aside" $?
rm -f "$T/mounts"; fresh; boot; grep -q "^ok" "$B/boot.log" && [ -f "$T/mounts" ]; ok "and a fresh install after all that boots and mounts again" $?
PX="$T/d6"; PB="$T/mod-pixelok"
pxboot() { ( export RV4A_ROOT="$PX" RV4A_PROPS="$T/d1.props" RV4A_PROC="$PX/proc"
             $SH -c ". '$MOD/common/aidl_common.sh'; . '$STUB'; rv4a_boot_check '$PB'" ); }
pxboot; grep -q "^ok: V3" "$PB/boot.log"; ok "Pixel: the created config passes the boot check" $?
cp "$PB/system/vendor/etc/audio_effects_config.xml" "$PX/vendor/etc/"; rm -f "$PB/.boot_incomplete"; pxboot
grep -q "^ok: V3" "$PB/boot.log"; ok "Pixel: already mounted by the manager (it carries our uuid): still fine" $?
mkcfg "$PX/vendor/etc/audio_effects_config.xml"; rm -f "$PB/.boot_incomplete"; pxboot
[ -f "$PB/created_config.rejected" ] && grep -q "now has its own" "$PB/status"; ok "Pixel: the phone gained its own config: ours set aside" $?
[ -f "$PB/skip_mount" ]; ok "Pixel: and a metamodule's copy stops being mounted too" $?
rm -f "$PX/vendor/etc/audio_effects_config.xml"
# Flashing over a created config, while it is mounted.
OLDM="$PX/data/adb/modules/rv4a_engine_aidl"; mkdir -p "$OLDM"
printf 'create=1\nprimary=/vendor/etc/audio_effects_config.xml\n' > "$OLDM/install.prop"
cp "$PB/created_config.rejected" "$PX/vendor/etc/audio_effects_config.xml"
install_case pxupdate "$PX" "$T/d1.props"; rc=$?
[ $rc = 0 ] && grep -q '^create=1' "$MP/install.prop" && [ -f "$MP/system/vendor/etc/audio_effects_config.xml" ] && [ ! -d "$MP/configs" ]
ok "Pixel: an update over our own created config stays a created config" $?
rm -rf "$OLDM" "$PX/vendor/etc/audio_effects_config.xml"

echo; echo "[6] the watch from late_start on (service.sh)"
# Options, as variables: LATE=1 (late-load root), FIRST_LOADED / LOADED (the
# library the first / every factory process maps), DECOY=<pid> (another
# vendor process that maps the effect interface library), DUMPSYS / PIDOF
# (answer sequences, "-" for none; DUMPSYS also makes the real
# rv4a_factory_pid run), BACK_AT=<s> (late-load: the factory is gone after the
# kill and comes back and registers <s> seconds in), CRASH_AT=<s> (the first
# factory process dies <s> seconds in and the last one takes its place),
# GAP=<s> (with CRASH_AT: the new process comes up <s> seconds after that),
# LOOP_AT="<s> ..." (each factory process dies at the next of these times and
# the next one in the list takes its place), TAKEOVER_AT=<s> (a newer
# service.sh starts <s> seconds in), NOEXE=1 (install.prop names no factory
# exe), NOFX=1 (the factory has no effect libraries loaded), DECOY_NDKV=<v>
# and DECOY_FX=1 (the other process's interface library version, and effect
# libraries loaded in it too), STATIC=1 (the factory links its interface code
# statically, so it maps no interface library), DECOY_LOOP_AT="<s> ..." (the
# other process restarts at each of these times, under a new pid),
# NOLINK="<pid> ..." (the executable of these processes cannot be read, as
# for one that exits between the look for our library and the readlink),
# GHOST="<pid> ..." (processes with our library loaded and no executable to
# read),
# LIMIT=<passes> (how long the watch runs, 40 passes by default).
# $LIBLOOKS then holds the time of every walk over /proc for our library.
svc_case() {  # svc_case <factory pids> <audioserver pids>: service check on a fresh install
  fresh; boot >/dev/null
  [ -n "${NOEXE:-}" ] && sed -i 's/^factory_exe=.*/factory_exe=/' "$B/install.prop"
  PR="$R/proc"
  rm -rf "$PR"; mkdir -p "$PR/1"   # no process left over from the case before
  first="${FIRST_LOADED:-}"
  # Only the process that is still up at the end has a /proc entry, and the
  # first one too when late-load looks at it before killing it. The earlier
  # ones in the list are gone by the time the watch looks, which is what makes
  # it look for their replacement.
  nh=$(printf '%s\n' $1 | wc -l); ih=0
  for h in $1; do
    ih=$((ih + 1))
    if [ $ih = "$nh" ] || [ -n "${LOOP_AT:-}" ] || { [ $ih = 1 ] && [ -n "${LATE:-}${CRASH_AT:-}" ]; }; then
      mkdir -p "$PR/$h"; ln -sfn /vendor/bin/hw/audiohalservice.qti "$PR/$h/exe"
      if [ -n "${STATIC:-}" ]; then : > "$PR/$h/maps"; else
        printf '7f00 r-xp 0 0:0 1 /vendor/lib64/android.hardware.audio.effect-V%s-ndk.so\n' "${NDKV:-2}" > "$PR/$h/maps"
      fi
      [ -n "${NOFX:-}" ] || printf '7f01 r-xp 0 0:0 1 /vendor/lib64/soundfx/%s\n' "${first:-${LOADED:-librv4a_aidl_v2.so}}" >> "$PR/$h/maps"
    fi
    first=""
  done
  for as_last in $2; do :; done
  mkdir -p "$PR/$as_last"
  if [ -n "${DECOY:-}" ]; then
    mkdir -p "$PR/$DECOY"; ln -sfn /vendor/bin/hw/vendor.audio.helper "$PR/$DECOY/exe"
    echo "7f00 r-xp 0 0:0 1 /vendor/lib64/android.hardware.audio.effect-V${DECOY_NDKV:-${NDKV:-2}}-ndk.so" > "$PR/$DECOY/maps"
    [ -n "${DECOY_FX:-}" ] && echo "7f01 r-xp 0 0:0 1 /vendor/lib64/soundfx/libhelperfx.so" >> "$PR/$DECOY/maps"
  fi
  # Events are timed from now on the test clock.
  c0="$(cat "$CLOCK")"; : > "$T/events"
  for h_last in $1; do :; done
  for h_first in $1; do break; done
  if [ -n "${BACK_AT:-}${CRASH_AT:-}" ]; then
    mkdir -p "$PR/.later"; mv "$PR/$h_last" "$PR/.later/"
  fi
  [ -n "${BACK_AT:-}" ] && echo "$((c0 + BACK_AT)) mv '$PR/.later/$h_last' '$PR/'; NO_FACTORY=" >> "$T/events"
  if [ -n "${CRASH_AT:-}" ]; then
    echo "$((c0 + CRASH_AT)) rm -rf '$PR/$h_first'" >> "$T/events"
    echo "$((c0 + CRASH_AT + ${GAP:-0})) mv '$PR/.later/$h_last' '$PR/'" >> "$T/events"
  fi
  if [ -n "${LOOP_AT:-}" ]; then
    mkdir -p "$PR/.later"; h_prev=""; k=0
    for h in $1; do
      if [ -n "$h_prev" ]; then
        k=$((k + 1)); at="$(echo $LOOP_AT | cut -d' ' -f$k)"
        mv "$PR/$h" "$PR/.later/"
        echo "$((c0 + at)) rm -rf '$PR/$h_prev'; mv '$PR/.later/$h' '$PR/'" >> "$T/events"
      fi
      h_prev="$h"
    done
  fi
  if [ -n "${DECOY_LOOP_AT:-}" ]; then
    d_prev="$DECOY"
    for at in $DECOY_LOOP_AT; do
      d_new=$((d_prev + 1))
      echo "$((c0 + at)) mv '$PR/$d_prev' '$PR/$d_new'" >> "$T/events"
      d_prev="$d_new"
    done
  fi
  for p in ${GHOST:-}; do
    mkdir -p "$PR/$p"; echo '7f01 r-xp 0 0:0 1 /vendor/lib64/soundfx/librv4a_aidl_v2.so' > "$PR/$p/maps"
  done
  for p in ${NOLINK:-}; do rm -f "$PR/$p/exe" "$PR/.later/$p/exe"; done
  [ -n "${TAKEOVER_AT:-}" ] && echo "$((c0 + TAKEOVER_AT)) echo 99999 > '$B/.watcher'" >> "$T/events"
  if [ -n "${LATE:-}" ]; then touch "$B/.late_load"; else rm -f "$B/.late_load"; fi
  rm -f "$T/kills"
  : > "$PR/1/mountinfo"
  for c in /vendor/etc/audio/sku_tuna/audio_effects_config.xml /vendor/etc/audio_effects_config.xml; do
    printf '1 2 0:1 /adb/modules/rv4a_engine_aidl/configs%s %s rw - ext4 /dev/x rw\n' "$c" "$c" >> "$PR/1/mountinfo"
    cp "$R$c" "$T/stock.$(basename "$(dirname "$c")")"
    [ -n "${HIDDEN:-}" ] || cp "$CF$c" "$R$c"   # what the factory sees through our mount
  done
  printf '%s\n' $1 > "$T/seq_host"; printf '%s\n' $2 > "$T/seq_as"
  sd=""; sp=""; ul=""
  if [ -n "${DUMPSYS:-}" ]; then printf '%s\n' $DUMPSYS > "$T/seq_dumpsys"; sd="$T/seq_dumpsys"; fi
  if [ -n "${PIDOF:-}" ]; then printf '%s\n' $PIDOF > "$T/seq_pidof"; sp="$T/seq_pidof"; fi
  [ -n "${BACK_AT:-}" ] && ul=1
  rm -f "$T/notify" "$T/umount" "$T/lookups" "$T/liblooks"
  grep -v boot_completed "$T/b.props" > "$T/s.props"
  [ -n "${NOBOOT:-}" ] || printf 'sys.boot_completed=1\n' >> "$T/s.props"
  ( export RV4A_ROOT="$R" RV4A_PROPS="$T/s.props" RV4A_PROC="$PR" RV4A_MONITOR_LIMIT="${LIMIT:-40}" \
           SEQ_HOST="$T/seq_host" SEQ_AS="$T/seq_as" LOOKUPS="$T/lookups" LIBLOOKS="$T/liblooks" NOTIFY="$T/notify" UMOUNT="$T/umount" KILLS="$T/kills" \
           NO_FACTORY="${SVC_NO_FACTORY:-}" BINDER_V="${BINDER_V:-}" TAP_LEFT="${TAP_LEFT:-}" TAP_MOD="$B" \
           SEQ_DUMPSYS="$sd" SEQ_PIDOF="$sp" EVENTS="$T/events" UNREGISTER_ON_KILL="$ul"
    $SH -c ". '$MOD/common/aidl_common.sh'; . '$STUB'; rv4a_service_check '$B'" ) >/dev/null 2>&1
  for c in /vendor/etc/audio/sku_tuna/audio_effects_config.xml /vendor/etc/audio_effects_config.xml; do
    cp "$T/stock.$(basename "$(dirname "$c")")" "$R$c"
  done
}
BINDER_V=2 svc_case "100" "200"
[ ! -f "$B/.boot_incomplete" ] && [ -d "$CF" ] && grep -q "running" "$B/status"; ok "healthy: marker cleared, status says running" $?
expect "a healthy HAL needs no process lookup while it is watched (40 ticks)" "$(wc -l < "$T/lookups")" 2
grep -q "loaded: yes" "$B/boot.log" && grep -q "binder V2" "$B/boot.log"; ok "it sees our library and the factory's version" $?
[ -s "$B/logcat.boot.txt" ]; ok "a filtered logcat is kept after boot" $?
LOADED=libother.so svc_case "100" "200"
grep -q "did not load" "$B/status" && [ -d "$CF" ]; ok "library not loaded: reported, nothing switched off" $?
HIDDEN=1 LOADED=libother.so svc_case "100" "200"
grep -q "none of our config copies is visible" "$B/status"; ok "our copies hidden: reported as such" $?
NOBOOT=1 LOOP_AT="3 6 9" svc_case "100 101 102 103" "200"
[ -d "$B/configs.rejected" ] && [ -f "$B/.boot_incomplete" ] && grep -q "kept restarting" "$B/status"
ok "three restarts before boot completes: switched off, marker kept" $?
grep -q "notification" "$T/notify"; ok "a notification is posted" $?
expect "both of our mounts are taken away so the restarts stop now" "$(grep -c "umount -l" "$T/umount")" 2
[ -s "$B/logcat.restart1.txt" ] && [ -s "$B/logcat.giveup.txt" ]; ok "logcat kept after each restart and on giving up" $?
svc_case "100" "200 201 202 203"
[ -d "$B/configs.rejected" ]; ok "audioserver restarting three times: switched off" $?
svc_case "100 101 101 101 101 101 101 101 101 101 101 101 101 101 101 101" "200"
[ -d "$CF" ] && grep -q "running" "$B/status" && [ ! -f "$B/.boot_incomplete" ]; ok "a single restart is not a crash loop" $?
NDKV=3 svc_case "100" "200"
[ -d "$B/configs.rejected" ] && grep -q "version does not match" "$B/status"; ok "factory has another interface version loaded: switched off" $?
BINDER_V=4 svc_case "100" "200"
[ -d "$B/configs.rejected" ] && grep -q "V4 over binder" "$B/boot.log"; ok "factory answers another version: switched off" $?
SVC_NO_FACTORY=1 svc_case "100" "200"
[ -d "$B/configs.rejected" ] && grep -q "did not start" "$B/status"; ok "factory never registered: switched off" $?
NOBOOT=1 svc_case "100" "200"
[ -d "$CF" ] && [ -f "$B/.boot_incomplete" ]; ok "boot not complete yet: nothing judged, marker kept" $?
[ ! -s "$T/kills" ]; ok "root at boot: the factory is never restarted" $?
LATE=1 FIRST_LOADED=libother.so BINDER_V=2 svc_case "100 101" "200 201"
expect "late-load: the factory's process is restarted once" "$(cat "$T/kills" 2>/dev/null)" "kill -9 100"
grep -q "back as pid 101, audioserver pid 201" "$B/boot.log" && grep -q "running" "$B/status" && [ -d "$CF" ] &&
  ! grep -q "^.*restart: factory" "$B/boot.log"
ok "late-load: our library is loaded after it, and that restart is not counted as a crash" $?
LATE=1 BINDER_V=2 svc_case "100" "200"
[ ! -s "$T/kills" ] && grep -q "already loaded" "$B/boot.log"; ok "late-load with our library already loaded: nothing restarted" $?
LATE=1 HIDDEN=1 FIRST_LOADED=libother.so svc_case "100" "200"
[ ! -s "$T/kills" ] && grep -q "left alone" "$B/boot.log"; ok "late-load with our copies not visible: nothing restarted" $?
LATE=1 FIRST_LOADED=libother.so svc_case "100" "200"
grep -q "did not come back" "$B/boot.log"; ok "late-load: a factory that does not come back is reported" $?
# Another vendor process (2201) maps the effect interface library and is
# listed in /proc before the factory, as on a Nothing Phone (3).
LATE=1 FIRST_LOADED=libother.so BINDER_V=2 DECOY=2201 DUMPSYS="28939 -" svc_case "28939 31375" "29220 32184"
grep -q "back as pid 31375" "$B/boot.log" && grep -q "running" "$B/status" && ! grep -q "pid 2201" "$B/boot.log"
ok "late-load, dumpsys silent after the restart: the factory is found by its exe, not the other process" $?
LATE=1 FIRST_LOADED=libother.so BINDER_V=2 DECOY=2201 DUMPSYS="28939 -" BACK_AT=4 svc_case "28939 31375" "29220 32184"
grep -q "back as pid 31375" "$B/boot.log" && grep -q "running" "$B/status" && ! grep -q "pid 2201" "$B/boot.log" &&
  ! grep -q "restart: factory" "$B/boot.log"
ok "late-load, the factory is back and registered only after 4s: still the right process" $?
BINDER_V=2 DECOY=2201 DUMPSYS="28939 -" PIDOF="- 31375" CRASH_AT=9 svc_case "28939 31375" "29220"
grep -q "restart: factory 28939 -> 31375" "$B/boot.log" && ! grep -q -e "-> 2201" -e "pid 2201" "$B/boot.log" && grep -q "running" "$B/status"
ok "a factory crash, the new process not up at the first look: it waits for it, never takes the other process" $?
# pidof goes by process name, and a factory started through a symlink or
# under another name never answers to its executable's.
BINDER_V=2 DECOY=2201 DUMPSYS="28939 31375" PIDOF="-" CRASH_AT=9 svc_case "28939 31375" "29220"
grep -q "restart: factory 28939 -> 31375" "$B/boot.log" && grep -q "running" "$B/status"
ok "a factory crash, pidof never knowing its name: the registered factory's pid is counted" $?
BINDER_V=2 DECOY=2201 DUMPSYS="28939 -" PIDOF="-" CRASH_AT=9 GAP=6 svc_case "28939 31375" "29220"
grep -q "restart: factory 28939 -> 31375" "$B/boot.log" && ! grep -q -e "-> 2201" -e "pid 2201" "$B/boot.log" && grep -q "running" "$B/status"
ok "and while it is not back, the other process is never taken for it" $?
# dumpsys names the factory once, but its executable cannot be read.
BINDER_V=2 DECOY=2201 DECOY_FX=1 DUMPSYS="28939 -" PIDOF="-" NOLINK=28939 CRASH_AT=9 svc_case "28939 31375" "29220"
grep -q "restart: factory 28939 -> 31375" "$B/boot.log" && ! grep -q -e "-> 2201" "$B/boot.log" && grep -q "running" "$B/status"
ok "a factory known for sure without its exe crashes: found again by our library, never the other process" $?
PIDOF="-" LOOP_AT="3 6 9" svc_case "100 101 102 103" "200"
[ -d "$B/configs.rejected" ] && grep -q "kept restarting" "$B/status" && grep -q "restart: factory 102 -> 103" "$B/boot.log"
ok "a crash loop, pidof never knowing its name: still switched off" $?
BINDER_V=2 DECOY=2201 DUMPSYS="-" svc_case "28939" "29220"
grep -q "registered after 0s: pid 28939" "$B/boot.log" && grep -q "running" "$B/status"
ok "dumpsys without --pid: the exe from the install picks the factory" $?
# No exe from the install either, and the other process is listed first.
NOEXE=1 NOFX=1 DECOY=2201 DECOY_NDKV=3 DUMPSYS="-" svc_case "28939" "29220"
[ -d "$CF" ] && ! grep -q "version does not match" "$B/status" && grep -q "pid 2201 is a guess" "$B/boot.log" &&
  grep -q "does not judge the version" "$B/boot.log"
ok "a guessed factory with another interface library and no binder answer: nothing switched off" $?
NOEXE=1 DECOY=2201 DECOY_FX=1 BINDER_V=2 DUMPSYS="-" svc_case "28939" "29220"
grep -q "registered after 0s: pid 28939" "$B/boot.log" && ! grep -q "is a guess" "$B/boot.log" && grep -q "running" "$B/status"
ok "both with effect libraries loaded: the one with our library is the factory" $?
LATE=1 LOADED=libother.so NOEXE=1 DECOY=2201 DECOY_FX=1 BINDER_V=2 DUMPSYS="-" svc_case "28939" "29220"
[ ! -s "$T/kills" ] && grep -q "not known for sure, so nothing is restarted" "$B/boot.log"
ok "late-load with only a guess for the factory: no process is restarted" $?
# A helper restarting is not the factory restarting, when the factory's pid
# is only a guess.
NOEXE=1 NOFX=1 DECOY=2201 DUMPSYS="-" PIDOF="-" DECOY_LOOP_AT="3 6 9" svc_case "28939" "29220"
[ -d "$CF" ] && [ ! -d "$B/configs.rejected" ] && ! grep -q "kept restarting" "$B/status" &&
  grep -q "moved from 2203 to 2204; not counted" "$B/boot.log"
ok "a guessed factory pid that keeps changing: not a crash loop" $?
NOEXE=1 NOFX=1 DECOY=2201 DUMPSYS="-" PIDOF="-" DECOY_LOOP_AT="3 6 9" svc_case "28939" "29220 29221 29222 29223"
[ -d "$B/configs.rejected" ] && grep -q "kept restarting" "$B/status"; ok "  audioserver restarting three times still is" $?
# Both have effect libraries loaded and neither has ours at the first look,
# so the helper listed first is the guess. The factory comes back with our
# library while the guess is still up, and only the helper moving makes the
# watch look again.
NOEXE=1 DECOY=2201 DECOY_FX=1 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" DECOY_LOOP_AT="6" LOOP_AT="3 12 15 18" \
  svc_case "28939 31375 31376 31377 31378" "29220"
grep -q "pid 2201 is a guess" "$B/boot.log" &&
  grep -q "pid 31375 has librv4a_aidl_v2.so loaded, so it is the factory" "$B/boot.log" &&
  ! grep -q -e "restart: factory 2201" -e "restart: factory 2202" -e "-> 31375" "$B/boot.log"
ok "a guessed pid moves and our library names the factory: taken for sure, the move not counted" $?
grep -q "restart: factory 31375 -> 31376" "$B/boot.log" && grep -q "restart: factory 31377 -> 31378" "$B/boot.log" &&
  [ -d "$B/configs.rejected" ] && grep -q "kept restarting" "$B/status"
ok "  and its restarts after that are counted" $?
# The same, but the helper never moves: the check after boot finds the
# factory by our library, and the helper's other interface library is not
# held against the install.
NOEXE=1 DECOY=2201 DECOY_FX=1 DECOY_NDKV=3 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" CRASH_AT=3 \
  svc_case "28939 31375" "29220"
grep -q "pid 2201 is a guess" "$B/boot.log" &&
  grep -q "librv4a_aidl_v2.so is loaded in pid 31375, not in pid 2201, so pid 31375 is the factory" "$B/boot.log" &&
  grep -q "factory pid 31375: librv4a_aidl_v2.so loaded: yes, interface library V2" "$B/boot.log"
ok "the check after boot hands over to the process with our library" $?
[ -d "$CF" ] && [ ! -d "$B/configs.rejected" ] && grep -q "running" "$B/status" && ! grep -q "restart: factory" "$B/boot.log"
ok "  status running, and the helper's V3 library switches nothing off" $?
NOEXE=1 DECOY=2201 DECOY_FX=1 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" LOOP_AT="3 30 33 36" \
  svc_case "28939 31375 31376 31377 31378" "29220"
grep -q "so pid 31375 is the factory" "$B/boot.log" && grep -q "restart: factory 31375 -> 31376" "$B/boot.log" &&
  grep -q "restart: factory 31377 -> 31378" "$B/boot.log" && [ -d "$B/configs.rejected" ] && grep -q "kept restarting" "$B/status"
ok "  and the watch follows that process: its restarts after the check are counted" $?
# The helper never moves and the factory loads our library only after the
# check after boot: it is found by the first look for it, after 10 passes.
NOEXE=1 DECOY=2201 DECOY_FX=1 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" LOOP_AT="20 23 26 29" \
  svc_case "28939 31375 31376 31377 31378" "29220"
expect "a guess that never moves: the factory with our library is found later, logged once" \
  "$(grep -c "pid 31378 has librv4a_aidl_v2.so loaded, so it is the factory" "$B/boot.log") $(grep -c "so it is the factory" "$B/boot.log")" "1 1"
grep -q "factory pid 31378: librv4a_aidl_v2.so loaded: yes" "$B/boot.log" && grep -q "running" "$B/status" &&
  [ -d "$CF" ] && ! grep -q "restart: factory" "$B/boot.log"
ok "  the check is made again on it and the status says running" $?
NOEXE=1 DECOY=2201 DECOY_FX=1 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" LOOP_AT="20 23 26 29 32 35 38" \
  svc_case "28939 31375 31376 31377 31378 31379 31380 31381" "29220"
grep -q "pid 31378 has librv4a_aidl_v2.so loaded, so it is the factory" "$B/boot.log" &&
  ! grep -q -e "restart: factory 2201" -e "-> 31378" "$B/boot.log" &&
  grep -q "restart: factory 31378 -> 31379" "$B/boot.log" && grep -q "restart: factory 31380 -> 31381" "$B/boot.log"
ok "  a crash loop found that way: the restarts after it are counted" $?
[ -d "$B/configs.rejected" ] && grep -q "kept restarting" "$B/status"; ok "  and it is switched off" $?
# The process with our library is gone before its executable is read, as
# happens in a crash loop. Taking it for sure without its executable would
# make the watch fall back to the search, which names the helper.
NOEXE=1 DECOY=2201 DECOY_FX=1 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" NOLINK=31378 LOOP_AT="20 23 26 29 32 35 38 41" \
  svc_case "28939 31375 31376 31377 31378 31379 31380 31381 31382" "29220"
! grep -q -e "-> 2201" -e "pid 31378 has" "$B/boot.log" &&
  grep -q "pid 31379 has librv4a_aidl_v2.so loaded, so it is the factory" "$B/boot.log"
ok "the process found by our library is gone before its exe is read: not taken, the next one is" $?
grep -q "restart: factory 31381 -> 31382" "$B/boot.log" && [ -d "$B/configs.rejected" ] && grep -q "kept restarting" "$B/status"
ok "  and the crash loop is still switched off" $?
NOEXE=1 DECOY=2201 DECOY_FX=1 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" NOLINK=31375 LOOP_AT="3 30 33 36 39" \
  svc_case "28939 31375 31376 31377 31378 31379" "29220"
grep -q "so pid 31375 is the factory" "$B/boot.log" && ! grep -q -e "-> 2201" "$B/boot.log" &&
  grep -q "pid 31376 has librv4a_aidl_v2.so loaded, so it is the factory" "$B/boot.log"
ok "the check after boot: a factory gone before its exe is read is judged, but not followed" $?
grep -q "restart: factory 31378 -> 31379" "$B/boot.log" && [ -d "$B/configs.rejected" ] && grep -q "kept restarting" "$B/status"
ok "  the next one is, and its crash loop is switched off" $?
# While the factory is a guess, the look for our library comes less often
# each time it finds nothing: after 10, 30 and 70 passes.
NOEXE=1 DECOY=2201 DECOY_FX=1 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" LOOP_AT="100" LIMIT=80 svc_case "28939 31375" "29220"
expect "a factory that loads our library later is found by a look that backs off" \
  "$(sed -n 's/^t=\([0-9]*\): pid 31375 has librv4a_aidl_v2.so loaded.*/\1/p' "$B/boot.log")" "$((c0 + 210))"
# A process with our library whose executable can never be read: it is looked
# for again on the next pass, but only a few times in a row, as every look is
# a walk over all of /proc. The first look is at registration.
looks() { awk -v z="$c0" '{ printf "%s%d", (NR > 1 ? " " : ""), $1 - z } END { print "" }' "$T/liblooks"; }
NOEXE=1 DUMPSYS="-" PIDOF="-" NOLINK=28939 svc_case "28939" "29220"
expect "a guess whose library host has no readable exe: looked for on the next pass, then less often" "$(looks)" "0 3 6 9 69"
grep -q "has librv4a_aidl_v2.so loaded, so it is the factory" "$B/boot.log"; [ $? != 0 ]; ok "  and it is never taken for sure" $?
DUMPSYS="28939 -" PIDOF="-" NOLINK=31375 svc_case "28939 31375" "29220"
[ "$(wc -l < "$T/liblooks")" -le 12 ]; ok "a factory known for sure that is gone, its replacement with no readable exe: few looks (40 passes)" $?
# The check after boot finds our library in a process that is already gone:
# nothing is judged, written or cleared, and the check comes again later.
BINDER_V=2 LOADED=libother.so GHOST=31375 svc_case "100" "200"
! grep -q "running" "$B/status" && [ -f "$B/.boot_incomplete" ] && grep -q "pid 31375 is gone already" "$B/boot.log" &&
  ! grep -q "watchdog cleared" "$B/boot.log"
ok "the check after boot, our library in a gone process: no running status, watchdog markers kept" $?
n=$(grep -c "is gone already" "$B/boot.log"); [ "$n" -ge 2 ] && [ "$n" -le 4 ]; ok "  and it is repeated a few times, not on every pass (got $n)" $?
# Linked statically and no dumpsys --pid: the search finds nothing, but our
# library names the factory.
NOEXE=1 STATIC=1 BINDER_V=2 DUMPSYS="-" svc_case "28939" "29220"
grep -q "registered after 0s: pid 28939 (/vendor/bin/hw/audiohalservice.qti)" "$B/boot.log" &&
  ! grep -q "is a guess" "$B/boot.log" && grep -q "running" "$B/status"
ok "a factory linked statically, nothing else to go by: the one with our library" $?
grep -q "factory pid 28939: librv4a_aidl_v2.so loaded: yes" "$B/boot.log"; ok "  and the check sees our library in it" $?
NOEXE=1 STATIC=1 DUMPSYS="-" PIDOF="-" LOOP_AT="3 6 9" svc_case "100 101 102 103" "200"
[ -d "$B/configs.rejected" ] && grep -q "restart: factory 102 -> 103" "$B/boot.log"
ok "  and its crash loop, pidof never knowing its name, is caught" $?
NOEXE=1 STATIC=1 DECOY=2201 DUMPSYS="-" PIDOF="-" LOOP_AT="3 6 9" svc_case "100 101 102 103" "200"
[ -d "$B/configs.rejected" ] && grep -q "restart: factory 102 -> 103" "$B/boot.log"
ok "  also with another process mapping the interface library" $?
STATIC=1 DECOY=2201 DUMPSYS="-" PIDOF="-" LOOP_AT="3 6 9" svc_case "100 101 102 103" "200 201 202 203"
[ -d "$B/configs.rejected" ] && grep -q "registered after 0s: pid 100 " "$B/boot.log"
ok "  and with the exe from the install" $?
# Linked statically and running the exe from the install, while a helper with
# effect libraries loaded is all the search finds.
LATE=1 FIRST_LOADED=libother.so STATIC=1 DECOY=2201 DECOY_FX=1 BINDER_V=2 DUMPSYS="-" svc_case "28939 31375" "29220 32184"
expect "late-load, linked statically: the process running the exe is restarted, not the helper" "$(cat "$T/kills" 2>/dev/null)" "kill -9 28939"
grep -q "registered after 0s: pid 28939 (/vendor/bin/hw/audiohalservice.qti)" "$B/boot.log" && grep -q "back as pid 31375" "$B/boot.log"
ok "  and it is the one followed" $?
LATE=1 LOADED=libother.so STATIC=1 DECOY=2201 DECOY_FX=1 BINDER_V=2 DUMPSYS="-" PIDOF="-" svc_case "28939" "29220"
[ ! -s "$T/kills" ] && grep -q "pid 2201 is a guess" "$B/boot.log" && grep -q "not known for sure, so nothing is restarted" "$B/boot.log"
ok "  nothing running the exe can be found: the helper is a guess and is never restarted" $?
# The factory is gone and not found again, and audioserver keeps restarting.
BINDER_V=2 DUMPSYS="-" PIDOF="-" CRASH_AT=3 GAP=300 svc_case "100 101" "200 201 202 203"
[ -d "$B/configs.rejected" ] && grep -q "restart: factory 100 -> not found, audioserver 202 -> 203" "$B/boot.log"
ok "audioserver restarts are counted while the factory is not found" $?
# audioserver is back first, the factory a few seconds later: one restart.
BINDER_V=2 DUMPSYS="-" PIDOF="-" CRASH_AT=3 GAP=6 svc_case "100 101" "200 201"
expect "  and a factory back after audioserver is the same restart" \
  "$(grep -c "restart:" "$B/boot.log") $(grep -c "the factory is back as pid 101" "$B/boot.log")" "1 1"
grep -q "running" "$B/status"; ok "  status running" $?
BINDER_V=2 TAKEOVER_AT=3 CRASH_AT=6 svc_case "100 101" "200"
grep -q "a newer service.sh (pid 99999) is watching now" "$B/boot.log" && ! grep -q "restart: factory" "$B/boot.log" &&
  ! grep -q "running" "$B/status" && [ -f "$B/.boot_incomplete" ] && [ -d "$CF" ]
ok "a newer service.sh takes over: the older one stops, counts nothing, judges nothing" $?

echo; echo "[7] action.sh switches it off and on again"
arm() { echo ". '$STUB'" >> "$B/common/aidl_common.sh"; }   # the installed copy, run as the manager runs it
act() {  # act [props]: runs the installed action.sh from / with its full path, as KernelSU does
  rm -f "$T/umount"
  ( cd / && export RV4A_ROOT="$R" RV4A_PROPS="${1:-$T/b.props}" RV4A_PROC="$R/proc" UMOUNT="$T/umount"
    $SH "$B/action.sh" ) > "$T/action.log" 2>&1
}
grep -v boot_completed "$T/b.props" > "$T/bc.props"; printf 'sys.boot_completed=1\n' >> "$T/bc.props"
fresh; boot >/dev/null; arm
printf '1 2 0:1 /adb/modules/rv4a_engine_aidl/configs/vendor/etc/audio_effects_config.xml /vendor/etc/audio_effects_config.xml rw - ext4 /dev/x rw\n' > "$R/proc/1/mountinfo"
act "$T/bc.props"
[ -d "$B/configs.off" ] && [ ! -d "$CF" ] && [ ! -d "$B/configs.rejected" ] && [ -f "$B/.off_by_hand" ]
ok "off: copies kept in configs.off, not in the safety folder" $?
grep -q "umount -l" "$T/umount" && grep -q "Reboot now" "$T/action.log"; ok "off: unmounted, reboot asked for" $?
grep -q "^Status before: installed for effect HAL V2" "$T/action.log" && grep -q "^Status now: switched off with the Action button" "$T/action.log"
ok "off: the output shows the status before and after" $?
grep -q "^description=.*Tap Action again to switch it back on" "$B/module.prop"; ok "off: the manager says how to switch it back on" $?
[ ! -f "$B/.boot_incomplete" ]; ok "off after boot completed: the boot marker is cleared" $?
grep -q "switched off with the Action button" "$B/boot.log"; ok "off: written to boot.log" $?
rm -f "$T/mounts"; boot
[ ! -f "$T/mounts" ] && grep -q "switched off with the Action button; the device runs stock" "$B/boot.log" && [ -d "$B/configs.off" ]
ok "a boot while off: nothing mounted, boot.log says why, copies kept" $?
grep -q "Tap Action again" "$B/status"; ok "a boot while off keeps the status" $?
act
[ -d "$CF" ] && [ ! -d "$B/configs.off" ] && [ ! -f "$B/.off_by_hand" ] && grep -q "On again. Reboot" "$T/action.log"
ok "second tap: copies back, marker gone" $?
grep -q "switched on again with the Action button" "$B/status"; ok "second tap: the status says so" $?
: > "$R/proc/1/mountinfo"   # the reboot after the first tap took our mount away
rm -f "$T/mounts" "$B/.boot_incomplete"; boot
grep -q "^ok: V2" "$B/boot.log" && expect "and the next boot checks and mounts both copies" "$(grep -c "mount -o bind $B/configs" "$T/mounts")" 2
act; act
[ -d "$CF" ] && [ ! -f "$B/.off_by_hand" ]; ok "off and on again a second time" $?
( cd "$B" && export RV4A_ROOT="$R" RV4A_PROPS="$T/b.props" RV4A_PROC="$R/proc" UMOUNT="$T/umount"
  $SH action.sh ) > "$T/action.log" 2>&1
[ -d "$B/configs.off" ] && grep -q "^Off" "$T/action.log"; ok "run as 'sh action.sh' from the module folder too" $?
act
# Off, then a system update changes a stock config: the next boot after the
# second tap still catches it.
act; cp "$R/vendor/etc/audio/sku_tuna/audio_effects_config.xml" "$T/keep.xml"
sed -i "s|bassboost\"|bassboost2\"|" "$R/vendor/etc/audio/sku_tuna/audio_effects_config.xml"
act; [ -d "$CF" ]; ok "on again after a stock config changed: no check at Action time" $?
rm -f "$B/.boot_incomplete"; boot
[ -d "$B/configs.rejected" ] && grep -q "for safety (the stock config changed)" "$B/status"; ok "the next boot sets the copies aside for safety" $?
cp "$T/keep.xml" "$R/vendor/etc/audio/sku_tuna/audio_effects_config.xml"
act
[ -d "$B/configs.rejected" ] && [ ! -d "$CF" ] && grep -q "Reinstall the" "$T/action.log" && grep -q "the stock config changed" "$T/action.log"
ok "Action after a safety stop: nothing restored, it says to reinstall and why" $?
# The watchdog's stop is undone in the manager, not here.
fresh; arm; rm -f "$B/.boot_incomplete"; touch "$B/.boot_incomplete"; echo 1 > "$B/.boot_strikes"; boot
[ -d "$B/configs.disabled" ]; act
[ -d "$B/configs.disabled" ] && [ ! -d "$CF" ] && grep -q "Switch the module on in" "$T/action.log"
ok "Action after a watchdog stop: nothing changed, it says to switch it on in the manager" $?
# Off, then the set-aside copies vanish (cleaned by hand): say reinstall.
fresh; arm; act; rm -rf "$B/configs.off"; act
[ ! -f "$B/.off_by_hand" ] && grep -q "Reinstall the module" "$T/action.log" && grep -q "are gone" "$B/status"
ok "second tap with the copies gone: it says to reinstall" $?
# Pixel: a created config the manager mounts.
install_case pixeltoggle "$PX" "$T/d1.props"; PB="$MP"
R0="$R"; B0="$B"; R="$PX"; B="$PB"; arm
act "$T/d1.props"
[ -f "$PB/created_config.off" ] && [ ! -f "$PB/system/vendor/etc/audio_effects_config.xml" ] && [ -f "$PB/skip_mount" ]
ok "Pixel off: created config set aside, skip_mount set" $?
act "$T/d1.props"
[ -f "$PB/system/vendor/etc/audio_effects_config.xml" ] && [ ! -f "$PB/created_config.off" ] && [ ! -f "$PB/skip_mount" ]
ok "Pixel on: created config back, skip_mount gone" $?
rm -f "$PB/.boot_incomplete"; pxboot; grep -q "^ok: V3" "$PB/boot.log"; ok "Pixel: and the next boot check passes" $?
touch "$PB/skip_mount"; act "$T/d1.props"; act "$T/d1.props"
[ -f "$PB/skip_mount" ]; ok "Pixel: a skip_mount that was already there is left alone" $?
R="$R0"; B="$B0"
# Installing over a module that was switched off with Action starts fresh.
fresh; arm; act; S="$T/seed"; rm -rf "$S"; mkdir -p "$S"; cp -r "$B/configs.off" "$B/.off_by_hand" "$S/"
SEED="$S" BINDER_V=2 install_case reseed "$R" "$T/b.props"; rc=$?
[ $rc = 0 ] && [ -d "$MP/configs" ] && [ ! -d "$MP/configs.off" ] && [ ! -f "$MP/.off_by_hand" ]
ok "a reinstall over a switched-off install clears the off state" $?
grep -q "second tap switches it" "$T/install-reseed.log"; ok "the installer explains the Action button" $?
# A move that fails leaves it as it was, not half off.
failmv() { echo "mv() { case \"\$*\" in *$1*) return 1 ;; esac; command mv \"\$@\"; }" >> "$B/common/aidl_common.sh"; }
fresh; arm; failmv configs.off; act "$T/bc.props"
[ -d "$CF" ] && [ ! -f "$B/.off_by_hand" ] && [ ! -s "$T/umount" ] && grep -q "Could not switch it off" "$T/action.log" &&
  ! grep -qs "Action" "$B/status"
ok "off fails: nothing changed, no marker left behind" $?
fresh; arm; XC="$B/system/vendor/etc/audio_effects_config.xml"; mkdir -p "${XC%/*}"; cp "$CF/vendor/etc/audio_effects_config.xml" "$XC"
failmv created_config.off; act "$T/bc.props"
[ -d "$CF" ] && [ ! -d "$B/configs.off" ] && [ -f "$XC" ] && [ ! -f "$B/skip_mount" ] && [ ! -f "$B/.off_by_hand" ]
ok "off half done: what moved is put back, no skip_mount" $?
# Off with Action, then boots that do not complete: not counted.
fresh; arm; act; touch "$B/.boot_incomplete"; echo 1 > "$B/.boot_strikes"; boot >/dev/null
[ ! -f "$B/disable" ] && [ ! -d "$B/configs.disabled" ] && [ -d "$B/configs.off" ] && [ ! -f "$B/.boot_incomplete" ] &&
  grep -q "Tap Action again" "$B/status"
ok "while off: an unfinished boot is not a strike" $?
echo "running, effect HAL V2, loaded by the effect factory" > "$B/status"; boot >/dev/null
grep -q "Tap Action again" "$B/status" && grep -q "^description=.*Tap Action again" "$B/module.prop"
ok "while off: each boot puts the Action status back" $?
touch "$B/disable"; act
[ -d "$CF" ] && grep -q "also switched off in the manager" "$T/action.log"; ok "on again while the manager has it off: it says so" $?
rm -f "$B/disable"; act; act
! grep -q "also switched off in the manager" "$T/action.log"; ok "on again without that: no such line" $?
# Action tapped just before the health check after boot.
echo 5 > "$T/tap"; TAP_LEFT="$T/tap" BINDER_V=2 svc_case "100" "200"
[ -d "$B/configs.off" ] && grep -q "Tap Action again" "$B/status"; ok "Action during the watch: the health check does not report it running" $?
echo 99 > "$T/tap"; TAP_LEFT="$T/tap" BINDER_V=2 svc_case "100" "200"
grep -q "running" "$B/status"; ok "and without a tap the same watch reports it running" $?
# Action tapped after the check after boot, just before the first look for
# our library finds the factory: that find makes no new check.
echo 10 > "$T/tap"; TAP_LEFT="$T/tap" NOEXE=1 DECOY=2201 DECOY_FX=1 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" LOOP_AT="20" \
  svc_case "28939 31375" "29220"
[ -d "$B/configs.off" ] && grep -q "Tap Action again" "$B/status"; ok "Action before a later find of the factory: the status stays off" $?
echo 10 > "$T/tap"; TAP_LEFT="$T/tap" NDKV=3 DECOY_NDKV=2 NOEXE=1 DECOY=2201 DECOY_FX=1 FIRST_LOADED=libother.so DUMPSYS="-" PIDOF="-" \
  LOOP_AT="20" svc_case "28939 31375" "29220"
[ -d "$B/configs.off" ] && grep -q "Tap Action again" "$B/status" && [ ! -s "$T/notify" ] && [ ! -d "$B/configs.rejected" ]
ok "  and a factory on another version then switches nothing off and posts nothing" $?

echo; echo "[8] scripts"
for s in "$MOD"/*.sh "$MOD"/common/*.sh; do
  $SH -n "$s"; ok "$(basename "$s") parses" $?
  grep -q "$CR" "$s"; [ $? != 0 ]; ok "$(basename "$s") has unix line endings" $?
done

echo; echo "$pass passed, $fail failed"
[ $fail = 0 ]
