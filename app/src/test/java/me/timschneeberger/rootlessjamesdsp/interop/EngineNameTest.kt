package me.timschneeberger.rootlessjamesdsp.interop

import me.timschneeberger.rootlessjamesdsp.interop.JamesDspRemoteEngine.PluginState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Telling the root module's builds apart by the name in its descriptor. */
class EngineNameTest {

    @Test
    fun `a module from before the root loudness, LUFS and smooth volume ids is outdated, not available`() {
        assertEquals(PluginState.Outdated, EngineName.state("RootfulViPER4Android engine v7"))
        assertEquals(PluginState.Outdated, EngineName.state("RootfulViPER4Android engine v6"))
        assertEquals(PluginState.Outdated, EngineName.state("RootfulViPER4Android engine v5"))
        assertEquals(PluginState.Outdated, EngineName.state("RootlessViPER4Android engine v4"))
        assertEquals(PluginState.Outdated, EngineName.state("RootlessViPER4Android engine"))
    }

    @Test
    fun `the current module and later ones are available`() {
        assertEquals(PluginState.Available, EngineName.state("RootfulViPER4Android engine v8"))
        assertEquals(PluginState.Available, EngineName.state("RootlessViPER4Android engine v12"))
    }

    @Test
    fun `a module that still calls itself Rootless is ours`() {
        assertEquals(PluginState.Outdated, EngineName.state("RootlessViPER4Android engine v4"))
        assertEquals(PluginState.Outdated, EngineName.state("RootfulViPER4Android engine v4"))
    }

    @Test
    fun `other engines behind the same uuid are still told apart`() {
        assertEquals(PluginState.Unsupported, EngineName.state("JamesDSP v3.06"))
        assertEquals(PluginState.Foreign, EngineName.state("JamesDSP v4.01"))
    }

    @Test
    fun `the module built from this tree is the newest version, and the app accepts it`() {
        // Run from the module directory under Gradle, the project root in some IDEs.
        val src = listOf("src/main/cpp/hal/JamesDspHalEffect.cpp", "app/src/main/cpp/hal/JamesDspHalEffect.cpp")
            .map(::File).first { it.isFile }.readText()
        val name = Regex(""""(RootfulViPER4Android engine[^"]*)"""").find(src)?.groupValues?.get(1)
        assertNotNull(name)
        assertEquals(EngineName.LATEST_VERSION, EngineName.version(name!!))
        assertEquals(PluginState.Available, EngineName.state(name))
    }

    @Test
    fun `only a module that says so gets large text parts`() {
        assertTrue(EngineName.takesLargeTextSlices("RootfulViPER4Android engine v9"))
        assertTrue(EngineName.takesLargeTextSlices("RootfulViPER4Android engine v9 AIDL"))
        assertTrue(EngineName.takesLargeTextSlices("RootfulViPER4Android engine v12"))
        // The current minimum still works, with the 256-byte parts.
        assertFalse(EngineName.takesLargeTextSlices("RootfulViPER4Android engine v8"))
        assertFalse(EngineName.takesLargeTextSlices("RootfulViPER4Android engine v8 AIDL"))
        assertFalse(EngineName.takesLargeTextSlices("RootlessViPER4Android engine v4"))
        // No number, stock JamesDSP, nothing installed.
        assertFalse(EngineName.takesLargeTextSlices("RootfulViPER4Android"))
        assertFalse(EngineName.takesLargeTextSlices("JamesDSP v4.01"))
        assertFalse(EngineName.takesLargeTextSlices(null))
    }

    @Test
    fun `only engine v10 and later runs Liveprog cards 2 to 4`() {
        assertTrue(EngineName.takesLiveprogSlots("RootfulViPER4Android engine v10"))
        assertTrue(EngineName.takesLiveprogSlots("RootfulViPER4Android engine v10 AIDL"))
        assertTrue(EngineName.takesLiveprogSlots("RootfulViPER4Android engine v11"))
        assertFalse(EngineName.takesLiveprogSlots("RootfulViPER4Android engine v9"))
        assertFalse(EngineName.takesLiveprogSlots("RootfulViPER4Android engine v9 AIDL"))
        assertFalse(EngineName.takesLiveprogSlots("RootfulViPER4Android engine v1"))
        assertFalse(EngineName.takesLiveprogSlots("RootfulViPER4Android"))
        assertFalse(EngineName.takesLiveprogSlots("JamesDSP v4.01"))
        assertFalse(EngineName.takesLiveprogSlots(null))
    }

    @Test
    fun `a module without Liveprog cards 2 to 4 is still usable`() {
        // v8 and v9 modules keep working with this app; only those cards grey out.
        assertEquals(PluginState.Available, EngineName.state("RootfulViPER4Android engine v9"))
        assertEquals(PluginState.Available, EngineName.state("RootfulViPER4Android engine v9 AIDL"))
        assertEquals(8, EngineName.REQUIRED_VERSION)
        assertTrue(EngineName.LIVEPROG_SLOTS_VERSION > EngineName.REQUIRED_VERSION)
        assertTrue(EngineName.LIVEPROG_SLOTS_VERSION <= EngineName.LATEST_VERSION)
    }

    @Test
    fun `a module without large text parts is still usable`() {
        assertEquals(PluginState.Available, EngineName.state("RootfulViPER4Android engine v${EngineName.LARGE_TEXT_SLICES_VERSION - 1}"))
        assertTrue(EngineName.LARGE_TEXT_SLICES_VERSION > EngineName.REQUIRED_VERSION)
    }

    @Test
    fun `the AIDL plugin carries the legacy name, so the same version`() {
        // It runs the same dispatch as the legacy module, so it has to carry
        // the same number, or the app takes it for a module left over from an
        // older build and asks for a flash that cannot help. It reads the
        // legacy descriptor's name at run time and adds " AIDL" to it.
        val src = listOf("../magisk/aidl/src/Rv4aAidlEffect.cpp", "magisk/aidl/src/Rv4aAidlEffect.cpp")
            .map(::File).first { it.isFile }.readText()
        assertTrue(src.contains("""desc.common.name = std::string(rv4a_legacy_name()) + " AIDL";"""))
        assertFalse(Regex("""common\.name = """").containsMatchIn(src))
        assertEquals(PluginState.Available, EngineName.state("RootfulViPER4Android engine v${EngineName.REQUIRED_VERSION} AIDL"))
        assertEquals(PluginState.Outdated, EngineName.state("RootfulViPER4Android engine v${EngineName.REQUIRED_VERSION - 1} AIDL"))
    }
}
