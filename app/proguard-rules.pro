# R8 rules for the release and preview builds.
#
# Names are kept as written, so anything looked up by name keeps working and
# the crash files show real class and method names. R8 still removes code
# nothing reaches and optimises what is left, so every entry point that is only
# reached by name needs a rule here: the native code, the manifest and XML are
# covered by aapt's own rules, the rest is listed below.
#
# Optimisation inlines methods and renumbers lines, so a frame in a crash file
# can carry an instruction offset instead of a source line, and an inlined
# method has no frame of its own. Retrace such a trace with the mapping.txt of
# the same build (build/outputs/apk-mapping/<flavour>/<type>/mapping.txt, also
# attached to the release). Turning optimisation off (-dontoptimize) would
# keep the traces exact but makes the arm64 APK 2.6 MB larger.

-dontobfuscate

# Crash files need file names and line numbers (see the note at the top about
# retracing).
# Signature and the annotations are what Gson, Retrofit and kotlinx.serialization
# read at run time.
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,EnclosingMethod,Exceptions,*Annotation*

# ---------------------------------------------------------------------------
# Native code
# ---------------------------------------------------------------------------

# Every class with a native method (JamesDspWrapper, JdspImpResToolbox,
# SofaReader). The JNI symbol is built from the class and method name, and the
# descriptor classes have to stay too.
-keepclasseswithmembers,includedescriptorclasses class * {
    native <methods>;
}

# libjamesdsp-wrapper looks these up by name: the interop package for
# JamesDspWrapper, its callback interface and EelVmVariable (FindClass, then
# the (String, String, boolean) constructor), and the four callback methods
# through GetMethodID on whatever class implements JamesDspCallbacks.
-keep class me.timschneeberger.rootlessjamesdsp.interop.** { *; }
-keep class me.timschneeberger.rootlessjamesdsp.interop.structure.** { *; }
-keepclassmembers class * implements me.timschneeberger.rootlessjamesdsp.interop.JamesDspWrapper$JamesDspCallbacks {
    <methods>;
}

# ---------------------------------------------------------------------------
# Classes created by name
# ---------------------------------------------------------------------------

# Fragments named in preference XML (app:fragment), navigation graphs and
# restored from saved state are instantiated through their no-argument
# constructor. Includes fragments outside the fragment package, such as
# globalfx.GlobalModeSettingsFragment.
-keep class * extends androidx.fragment.app.Fragment {
    <init>();
}
-keep class me.timschneeberger.rootlessjamesdsp.fragment.** { *; }

# Preference and view classes inflated from XML.
-keep class me.timschneeberger.rootlessjamesdsp.preference.** {
    <init>(...);
}
-keep class me.timschneeberger.rootlessjamesdsp.view.** {
    <init>(...);
}

# Shizuku starts this class by name in its own process and builds it with
# either constructor; the binder stub dispatches into the rest.
-keep class me.timschneeberger.rootlessjamesdsp.capture.ShizukuCaptureUserService { *; }

# hidden-api-impl: IAudioPolicyService is declared in the framework's own
# package so the binder descriptor matches, and must not be merged or stripped.
-keep class me.timschneeberger.hiddenapi_impl.** { *; }
-keep class android.media.IAudioPolicyService { *; }

# Framework classes that hidden-api-impl compiles against (hidden-api-stubs) and
# that only exist on the device.
-dontwarn android.permission.IPermissionManager
-dontwarn android.permission.IPermissionManager$Stub
-dontwarn com.android.internal.app.IAppOpsService
-dontwarn com.android.internal.app.IAppOpsService$Stub

# OkHttp's optional TLS providers; it only uses them when they are installed.
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# ShizukuSystemServerApi.exec reaches this private method by reflection.
-keepclassmembers class rikka.shizuku.Shizuku {
    private static *** newProcess(...);
}

# ---------------------------------------------------------------------------
# Listeners the framework holds weakly
# ---------------------------------------------------------------------------

# SharedPreferences keeps its change listeners in a WeakHashMap, so the field
# that holds the listener is the only strong reference to it. When the field is
# only ever written, R8 drops it and the listener is collected and stops being
# called (DumpManager, SmoothVolumeController, ...). Keep every field of that
# type. Other registrations in the app (AudioManager and MediaRouter callbacks,
# broadcast receivers, RoutingObserver callbacks, view delegates) are held
# strongly by the thing they are registered with.
-keepclassmembers class me.timschneeberger.rootlessjamesdsp.** {
    android.content.SharedPreferences$OnSharedPreferenceChangeListener *;
}

# ---------------------------------------------------------------------------
# Serialisation
# ---------------------------------------------------------------------------

# Gson fills these by reflection from the AutoEq API response.
-keep class me.timschneeberger.rootlessjamesdsp.model.api.** { *; }

# Classes carried in a Bundle or an Intent as java.io.Serializable.
-keepclassmembers class me.timschneeberger.rootlessjamesdsp.** implements java.io.Serializable {
    static final long serialVersionUID;
    private static final java.io.ObjectStreamField[] serialPersistentFields;
    private void writeObject(java.io.ObjectOutputStream);
    private void readObject(java.io.ObjectInputStream);
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
    <fields>;
}

# kotlinx.serialization (Profile, Translator), Retrofit, WorkManager, Room and
# hiddenapibypass ship their own rules.

# ---------------------------------------------------------------------------
# Kept from before R8 was on
# ---------------------------------------------------------------------------

-keep class dev.doubledot.doki.** { *; }
