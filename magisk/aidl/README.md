# Root mode on AIDL effect HAL phones

EXPERIMENTAL. This is a separate module from the normal `rv4a_engine` one,
published with each release as `RootfulViPER4Android-AIDL-module-<version>.zip`.
The name must not contain `engine-module`: apps up to 4.6.0 offer the first zip
with that in its name as the update for every rooted phone.

## What it is

Newer phones (Android 14 and later on most vendors) run audio effects behind
the **AIDL effect HAL**. The legacy module cannot help there: the audio server
no longer loads legacy effect libraries itself.

The vendor's effect factory (`android.hardware.audio.effect.IFactory/default`)
still works from a config file, though. It reads `audio_effects_config.xml`,
`dlopen`s every library listed in it and looks up three functions:

```
binder_exception_t createEffect(const AudioUuid*, std::shared_ptr<IEffect>*);
binder_exception_t queryEffect(const AudioUuid*, Descriptor*);
binder_exception_t destroyEffect(const std::shared_ptr<IEffect>&);
```

So the engine ships as such a plugin, `librv4a_aidl_v<N>.so`, and the module
adds it to that config. Nothing replaces, proxies or restarts the factory. If
the library cannot be loaded at all, our effect is missing and every other
effect works. If it loads but its `queryEffect` fails, AOSP's factory stops
answering its effect list at that point, and the effects it would have listed
after ours go missing too. Our `queryEffect` only copies a constant
descriptor, so it has nothing that can fail.

## The plugin

```
src/Rv4aAidlEffect.cpp   createEffect, queryEffect; the effect class
src/LegacyBridge.cpp     calls into the legacy effect's own entry points
aosp/<tag>/              AOSP's EffectImpl, EffectContext, EffectThread
interfaces/              frozen AIDL snapshots (see interfaces/README.md)
fmq/, compat/            libfmq and the platform headers the NDK lacks
```

- **AOSP's `EffectImpl`** does the IEffect protocol: open, close, reopen,
  commands, the state machine, the audio queues and the event flag the
  framework wakes the effect with. It is taken unmodified from the Android
  release that froze each version.
- **The effect is the legacy one.** `Rv4aAidlEffect.cpp` creates a legacy
  effect through `EffectCreate` from `app/src/main/cpp/hal/JamesDspHalEffect.cpp`
  and forwards to its `command` and `process`. Every root mode fix (buffered
  payloads for Liveprog, impulse responses, GraphicEQ and DDC, payload hashes,
  the refusal to enable empty subsystems, GET_PARAM for the engine's pid and
  rate) applies to both paths from one source. The shape follows anonymix007's
  JamesDSP AIDL wrapper.
- **The app needs no AIDL code.** The framework already hands a legacy
  `setParameter` or `getParameter` to an AIDL effect as a `VendorExtension`
  whose `DefaultExtension` holds the whole `effect_param_t`
  (`AidlConversionEffect.cpp`); the plugin passes those bytes to the legacy
  effect unchanged, and its reply back.
- **One build per effect HAL version.** The factory and the plugin exchange
  C++ objects in one process, so their layouts must match. `IFactory` is the
  same from V1 to V4, but `Flags` (inside `Descriptor`) changed in V2 and V4
  and `IEffect` gained `reopen()` in V2. V2 is Android 15, V3 is 16, V4 is 17.
  A phone runs its vendor's version, which can be older than its Android.
- **The same name.** The descriptor's name is the legacy effect's own
  (`RootfulViPER4Android engine v8` today) with ` AIDL` after it, read from the
  legacy descriptor at run time, so the app's engine version check treats
  both paths alike and they cannot drift apart.
- **Linking.** Only `createEffect`, `queryEffect` and `destroyEffect` are
  exported; libc++, the interface code and the legacy effect are private.
  Runtime dependencies: libbinder_ndk, liblog, libc, libm, libdl. 16 KB
  aligned. Strict linking. `check-elf.sh` enforces all of this.
- **Never abort.** Unsupported configurations are refused with
  `EX_ILLEGAL_ARGUMENT` before they reach AOSP code that would abort, and the
  logging shim does not abort on fatal. Float layouts with a front left/right
  pair are supported, including 5.1 and 7.1: the stereo DSP processes that
  pair and all other channels pass through unchanged. Index layouts use
  channels 0 and 1. Input and output layouts and rates must match; the DSP's
  internal resampler handles unusual stream rates, not conversion between two
  different rates in the effect interface.

### USB and direct playback

The engine is a software insert, not a hardware-offload effect. A direct,
offloaded, mmap, exclusive USB, or otherwise bypassing playback path may never
send audio through it, regardless of the USB DAC's channel layout or sample
rate. Advertising offload support would not make that audio available to the
engine. Depending on the device, fast tracks can bypass a global software
effect too. The module does not automatically modify audio policy or vendor
properties, since a device-specific policy change can break other audio routes.

Known limit: the plugin carries its own copy of the IEffect binder class. When
audioserver hands an effect back to the factory's `destroyEffect`, the factory
sees a proxy rather than the object it created, cannot find it in its map, and
keeps the closed shell of that one effect (a few hundred bytes; the engine
itself is freed by `close()`). The same is true of any plugin that embeds its
interface code, which every NDK-built plugin has to.

## The module (`module/`)

`customize.sh` installs only when everything matches; `common/aidl_common.sh`
holds the logic, shared with the boot scripts and the host tests.

1. **Root at boot, or not.** Late-load root (KernelSU's late-load mode,
   temporary root) mounts the module after the audio HAL read its config, so
   `service.sh` checks the current boot and mounts, not an installer marker.
   When live activation is necessary, it resolves the owning init service
   from `init.svc_debug_pid.*` (or an exact, unique executable match in init
   declarations on production builds) and requests `ctl.restart`, only when our lines
   and library are visible and the library is not loaded yet. There is no
   raw PID kill or vendor-specific service-name list. This interrupts **all
   audio**, including calls and alarms, when the factory shares the core HAL.
   A bounded PID/registration/binder check must succeed; failure removes our
   config entries before one stock-audio recovery attempt. An unidentifiable
   init owner leaves activation inactive rather than killing an arbitrary PID.
   KernelSU 3 and later mount module files only through a metamodule, so
   without one it is refused (or, when the version is unknown, installed with
   a note; the boot script then reports that the library was not mounted).
   Unknown root is reported as unknown, never assumed to be Magisk.
2. **Which HAL.** AIDL when `IFactory/default` is registered. An HIDL phone is
   sent to the normal module.
3. **Which version.** The factory's own answer over binder
   (`getInterfaceVersion`, transaction 16777215), then the interface library
   its process has loaded, then the VINTF manifests. The manifest can
   disagree with what the factory was built against (seen on Qualcomm), and
   the layout follows the build, so a disagreement is only reported. A
   binder answer that disagrees with the loaded library is refused. V2, V3
   and V4 are installed; V1 (Android 14 vendors) is refused, because that
   factory only accepts effect names it already knows and has no `type=`.
4. **Conflicts.** Stock JamesDSP, LightningDSP, the legacy module, PIXAML and
   ViPERFX_RE must be gone (same effect uuid, or a replaced factory). AML is
   not supported yet. Another module shipping, or anything mounted over, one
   of the configs below is refused by name.
5. **Which configs.** Every copy the factory could read: the names
   `audio_effects_config.xml` plus any `audio_effects_config*.xml` written in
   the factory's own binary or libraries (Samsung's `_sec`, Qualcomm's
   `_stub` in stub mode), in its APEX's `etc/`, `/odm/etc`, every
   `/vendor/etc/audio/sku_*`, `/vendor/etc/audio`, `/vendor/etc` and
   `/system/etc`. A copy the factory ignores is harmless; a missed one means
   no effect. The one AOSP's order picks is reported as the primary.
6. **Pixel** ships no config: its factory has `/vendor/etc/audio_effects_config.xml`
   built in. Creating that file may hide the phone's own effects while the
   module is on, so it is opt-in (`touch /data/local/tmp/rv4a-aidl-pixel`),
   and the created file is mounted by the root manager.
7. **Patching.** Two lines are added to each copy, one in `<libraries>` and one
   in `<effects>`, with the line ending of the lines around them (mixed CRLF
   files exist); every other byte is kept, and each result is checked before
   use. The copies go to `configs/`, never to `system/`.
8. **Labels.** `vendor_file` for the library; each config copy gets its
   original's label.

Mounting: the root manager mounts only the library (a new file in
`/vendor/lib64/soundfx` needs its overlay). The installer resolves partition,
`lib64` and `soundfx` symlinks before choosing a module destination: Magisk
uses `system/vendor/...` for a separate vendor partition; KernelSU and APatch
use top-level `vendor/...`. Integrated partitions and links into other
supported partitions follow their resolved destination instead. Unmountable
destinations are rejected rather than silently staged in the wrong tree.
The chosen module path is recorded in `install.prop`, including for opt-in
created configs. After mounting on KernelSU/APatch, visibility is checked in
init's namespace against the factory's `/odm`, `/vendor`, `/system`
`lib64/soundfx` search order; a different copy earlier in that order is not
accepted. The config copies are bind
mounted over the device's files by the module itself, in init's mount
namespace: in `post-fs-data.sh` on Magisk, in `post-mount.sh` on KernelSU and
APatch (after their overlay, which would otherwise cover them), with a
`service.sh` fallback for managers without those hooks, and only when
the library is really visible there. So a copy can be taken away at any time
on every manager, which an overlay of the whole partition does not allow.
Temporary root still needs a mechanism to mount the new library file; this
module does not write into vendor or invent a partition overlay for an unknown
root implementation. Without that mount it reports inactive and leaves audio
alone. If a root session does not run module hooks, after activating the module
and mounting its library, run `sh /data/adb/modules/rv4a_engine_aidl/service.sh`
as root (it remains running as the watchdog). Do not run it from a staged
`modules_update` directory. No reboot is needed for this live activation.

Boot safety (`post-fs-data.sh`, `service.sh`, `action.sh`):

- Two distinct early, known-manager boots that do not complete switch the
  module off. Markers contain the kernel boot ID: repeated hooks in the same
  boot do not add strikes. Late/unknown-root sessions clear stale markers;
  ending a temporary-root session is not counted as a failed Android boot.
  The watch stops without quarantine if root credentials or access to init's
  mount namespace disappear. A root implementation still needs to keep the
  watchdog alive for runtime recovery to be possible.
- Before mounting: if the vendor build, the declared effect HAL version or a
  stock config changed since install, or a copy or the library fail a check,
   the copies are set aside for good. After unmounting, the factory's next
   start reads stock files; an already-loaded library stays until restart.
- From the late_start stage on, before boot completes: the factory must
   register within 120 s. Its PID is watched during registration and live
   activation too, so a plugin crash loop does not get the whole timeout to
   keep crashing. Three restarts of its process or of
  audioserver within three minutes count as a crash loop, for the whole
   boot, even when only one process restarts or the other is missing. Missing
   processes or a nonresponsive binder for 30 s also trigger recovery. Probes
   require both the interface version and a read-only `queryEffects` call, so
   a cached version reply alone does not count as a working factory. Every
   binder probe has a five-second timeout. The copies are set aside and our
   mounts are taken away (so
  the HAL's next start reads the stock files and sound comes back without a
   reboot), one init-managed recovery is attempted, and a notification is
   posted. If unmounting fails, no restart with the suspect config is attempted.
   For an opt-in created config, a bind-mounted copy without our entries hides
   the metamodule's still-mounted file until reboot. This removes the plugin;
   restoring the original absence of that file still requires a reboot.
- Once boot completed and things are quiet for 15 s: our library must be in
  the factory's memory with the matching version (binder answer or loaded
   library); otherwise the status says what is missing. This check repeats
   every minute and after process changes, rather than stopping after boot.
- A filtered logcat is kept in the module folder after boot, after each
  restart and when the module gives up, since the factory's start-up lines
  rotate out quickly.
- `action.sh` (the manager's Action button) switches it off by hand.
- The manager's module description shows the last decision.

`rv4a-aidl-diag.sh` is read-only and writes one text file with everything a
tester needs to send: device and versions, root manager and metamodule, HAL
kind and version from all three sources, the factory's process, init service
and config names, every effect config with our lines and mounts, the module's
logs, matching log lines, SELinux denials, audio_flinger and tombstones. It
also covers HIDL phones, for the legacy module.

## Building and testing

```
magisk/aidl/build.sh                     # all versions, arm64-v8a and x86_64, ELF-checked
magisk/aidl/package.sh magisk/aidl/out/libs out.zip [abis] [versions]
tools/run_aidl_harness.sh emulator-5554  # x86_64 harness on an emulator
bash magisk/aidl/tests/test_module.sh    # installer and boot scripts, on Linux or WSL
```

`tools/aidl_plugin_harness.cpp` plays the factory (dlopen, queryEffect,
createEffect in process) and audioserver (every call over a binder proxy, the
audio queues and event flag) around the real library, and compares the output
bit for bit with the legacy effect.

## What has been verified on hardware

Test builds ran on a OnePlus 15 (Android 16, effect HAL V3) and a Realme GT8
(Android 16, effect HAL V2), both on KernelSU
([#26](https://github.com/alienware377/RootlessViPER4Android/issues/26)). The
vendor factory read the patched configs and loaded the library with no SELinux
denials reported, and Clarity, Liveprog, Dynamic system and the convolver
worked on the GT8.

## What has not been verified

Effect HAL V4 on a real phone; the engine v8 build on any real phone; whether
post-mount runs before the audio HAL on every KernelSU version; whether
Pixel's factory adds a created config to its built-in effects or replaces
them; offload and Bluetooth paths; CPU use in the HAL process; and the
init-managed live activation, rollback and the watchdog on a real broken
install. The shell fixtures exercise these failure paths; they do not prove
that every vendor HAL recovers correctly on hardware.

## History

An earlier version built a standalone service meant to replace
`IFactory/default`; AOSP's factory hardcodes that instance name, so it could
not work and was removed.
