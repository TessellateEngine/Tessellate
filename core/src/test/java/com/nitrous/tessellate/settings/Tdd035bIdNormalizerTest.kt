package com.nitrous.tessellate.settings

import com.nitrous.tessellate.modding.ConsentTier
import com.nitrous.tessellate.modding.ModCapabilities
import com.nitrous.tessellate.modding.ModManifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM contract tests for TDD-035b ID normalization, closed control set,
 * capabilities, addonsAllowed policy, stable identity, and legacy ModPermissions removal.
 */
class Tdd035bIdNormalizerTest {

    @Test
    fun `normalizes segments and enforces charset, colon ban, and 128-char full ID cap`() {
        assertEquals("my_section-1", ModSettingsIdNormalizer.normalizeSegment("  My_Section-1  "))
        assertNull(ModSettingsIdNormalizer.normalizeSegment("bad:colon"))
        assertNull(ModSettingsIdNormalizer.normalizeSegment("bad.dot"))
        assertNull(ModSettingsIdNormalizer.normalizeSegment("bad space"))
        assertNull(ModSettingsIdNormalizer.normalizeSegment(""))

        assertEquals("moda:performance", ModSettingsIdNormalizer.buildNamespacedId("ModA", "Performance"))
        assertNull(ModSettingsIdNormalizer.buildNamespacedId("moda", "nested:id"))

        val exactMod = "m"
        val exactLocal = "a".repeat(ModSettingsIdNormalizer.MAX_FULL_ID_LENGTH - 2)
        val exactFull = ModSettingsIdNormalizer.buildNamespacedId(exactMod, exactLocal)
        assertNotNull(exactFull)
        assertEquals(ModSettingsIdNormalizer.MAX_FULL_ID_LENGTH, exactFull!!.length)

        val tooLongLocal = "a".repeat(ModSettingsIdNormalizer.MAX_FULL_ID_LENGTH - 1)
        assertNull(ModSettingsIdNormalizer.buildNamespacedId(exactMod, tooLongLocal))

        assertEquals("moda:opt_1", ModSettingsIdNormalizer.normalizeFullId("  ModA:Opt_1 "))
        assertNull(ModSettingsIdNormalizer.normalizeFullId("moda:sub:opt"))
        assertNull(ModSettingsIdNormalizer.normalizeFullId("noseparator"))
        assertEquals("fov", ModSettingsIdNormalizer.canonicalizeForLookup("FOV"))
        assertEquals("moda:opt_1", ModSettingsIdNormalizer.canonicalizeForLookup("MODA:OPT_1"))
    }

    @Test
    fun `closed 034_5 control set allows exactly the 8 spec types and rejects button, selector, and custom`() {
        val allowed = listOf(
            "toggle", "slider", "cycling", "dropdown",
            "text_field", "variance", "keybind", "color_picker"
        )
        assertEquals(8, ModSettingsIdNormalizer.ALLOWED_MOD_CONTROL_TYPES.size)
        for (type in allowed) {
            assertNotNull("Expected '$type' to be allowed", ModSettingsIdNormalizer.parseAllowedModControlType(type))
        }
        assertNull(ModSettingsIdNormalizer.parseAllowedModControlType("button"))
        assertNull(ModSettingsIdNormalizer.parseAllowedModControlType("selector"))
        assertNull(ModSettingsIdNormalizer.parseAllowedModControlType("custom_dial"))
    }

    @Test
    fun `settings register capabilities are normal tier and AddonsAllowedPolicy is removed per TDD-035_2`() {
        assertEquals(ConsentTier.NORMAL, ModCapabilities.describe(ModCapabilities.SETTINGS_REGISTER_OWN)?.tier)
        assertEquals(ConsentTier.NORMAL, ModCapabilities.describe(ModCapabilities.SETTINGS_REGISTER_VANILLA)?.tier)

        val classExists = try {
            Class.forName("com.nitrous.tessellate.modding.AddonsAllowedPolicy")
            true
        } catch (_: ClassNotFoundException) {
            false
        }
        assertFalse("AddonsAllowedPolicy must be removed per TDD-035.2", classExists)
    }

    @Test
    fun `stable identity prefers explicit id and distinguishes unrelated replacements with same textual id`() {
        val explicit = ModManifest(id = "shared", name = "Shared", author = "Alice", stableIdentity = "id:alice-shared-v1")
        assertEquals("id:alice-shared-v1", explicit.effectiveStableIdentity("fp-ignored"))

        val modA = ModManifest(id = "shared", name = "Shared", author = "Alice")
        val modB = ModManifest(id = "shared", name = "Shared", author = "Mallory")
        assertNotEquals(modA.effectiveStableIdentity(), modB.effectiveStableIdentity())
        assertEquals(modA.effectiveStableIdentity("abc"), modA.effectiveStableIdentity("abc"))
    }

    @Test
    fun `legacy ModPermissions class is completely removed`() {
        val classExists = try {
            Class.forName("com.nitrous.tessellate.modding.ModPermissions")
            true
        } catch (_: ClassNotFoundException) {
            false
        }
        assertFalse("Legacy ModPermissions must be removed per TDD-035b", classExists)
    }
}
