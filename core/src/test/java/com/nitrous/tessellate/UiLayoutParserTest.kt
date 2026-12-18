// Total tests in this file: 4
package com.nitrous.tessellate

import com.nitrous.tessellate.storage.WorldStorage
import com.nitrous.tessellate.ui.model.ButtonUiLayout
import com.nitrous.tessellate.ui.model.HotbarUiLayout
import com.nitrous.tessellate.ui.model.InventoryUiLayout
import com.nitrous.tessellate.ui.model.UiLayoutParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class UiLayoutParserTest {

    @Test
    fun parseJson_parsesValidCustomValues_andKeepsDefaultsForOmittedSections() {
        val json = """
            {
              "hotbar": {
                "background": { "u1": 0.1, "v1": 0.2, "u2": 0.8, "v2": 0.4 },
                "selection": { "u1": 0.0, "v1": 0.5, "u2": 0.2, "v2": 0.7 },
                "sliceU": 0.05,
                "sliceV": 0.02
              },
              "inventory": {
                "panelWidth": 200.0,
                "panelHeight": 180.0,
                "mainInventory": {
                  "startX": 10.0,
                  "startY": 90.0,
                  "slotStride": 20.0,
                  "innerInset": 2.0,
                  "innerSize": 16.0,
                  "cols": 9,
                  "rows": 3
                }
              }
            }
        """.trimIndent()

        val parsed = UiLayoutParser.parseJson(json)
        assertNotNull(parsed)
        parsed!!

        assertEquals(0.1f, parsed.hotbar.background.u1, 1e-5f)
        assertEquals(0.8f, parsed.hotbar.background.u2, 1e-5f)
        assertEquals(0.05f, parsed.hotbar.sliceU, 1e-5f)
        assertEquals(0.02f, parsed.hotbar.sliceV, 1e-5f)

        // Omitted buttons section falls back to ButtonUiLayout defaults
        assertEquals(ButtonUiLayout(), parsed.buttons)

        assertEquals(200f, parsed.inventory.panelWidth, 1e-5f)
        assertEquals(180f, parsed.inventory.panelHeight, 1e-5f)
        assertEquals(10f, parsed.inventory.mainInventory.startX, 1e-5f)
        assertEquals(20f, parsed.inventory.mainInventory.slotStride, 1e-5f)
    }

    @Test
    fun parseJson_sanitizesInvalidUvRectsAndOutOfRangeGridBounds() {
        val json = """
            {
              "hotbar": {
                "background": { "u1": 0.9, "v1": 0.8, "u2": 0.2, "v2": 0.1 },
                "sliceU": 5.0
              },
              "inventory": {
                "panelWidth": -10.0,
                "craftingGrid": {
                  "slotStride": 0.5,
                  "cols": 99,
                  "rows": 0
                }
              }
            }
        """.trimIndent()

        val parsed = UiLayoutParser.parseJson(json)
        assertNotNull(parsed)
        parsed!!

        val defaultHotbar = HotbarUiLayout()
        val defaultInv = InventoryUiLayout()

        // Inverted UV rect falls back to defaults
        assertEquals(defaultHotbar.background, parsed.hotbar.background)
        // Oversized sliceU clamped inside background U span * 0.45f
        val maxSpanU = (defaultHotbar.background.u2 - defaultHotbar.background.u1) * 0.45f
        assertTrue(parsed.hotbar.sliceU <= maxSpanU + 1e-6f)

        // Negative panelWidth falls back; grid bounds clamped cleanly
        assertEquals(defaultInv.panelWidth, parsed.inventory.panelWidth, 1e-5f)
        assertEquals(defaultInv.craftingGrid.slotStride, parsed.inventory.craftingGrid.slotStride, 1e-5f)
        assertEquals(18, parsed.inventory.craftingGrid.cols)
        assertEquals(1, parsed.inventory.craftingGrid.rows)
    }

    @Test
    fun parseJson_returnsNullForBlankOrMalformedJson() {
        assertNull(UiLayoutParser.parseJson(""))
        assertNull(UiLayoutParser.parseJson("   \n  "))
        assertNull(UiLayoutParser.parseJson("{ not valid json"))
    }

    @Test
    fun worldStorageContract_resolvesWorldDirectoryPureJvm() {
        val baseDir = File("/tmp/tessellate_saves")
        val storage = object : WorldStorage {
            override fun resolveWorldDirectory(worldId: String): File {
                return File(baseDir, worldId)
            }
        }
        assertEquals(File(baseDir, "my_world"), storage.resolveWorldDirectory("my_world"))
    }
}
