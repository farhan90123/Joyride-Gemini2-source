package inc.`fun`.joyride.tools

import org.junit.Assert.*
import org.junit.Test

class FrameHasherAndToolsTest {

    @Test
    fun dHashDetectsIdenticalAndChangedFrames() {
        val flat = IntArray(72) { 100 }
        val h1 = FrameHasher.dHashFrom9x8(flat)
        val h2 = FrameHasher.dHashFrom9x8(flat)
        assertEquals(0, FrameHasher.hammingDistance(h1, h2))
        assertFalse(FrameHasher.hasMeaningfulChange(h1, h2))

        val gradient = IntArray(72) { i -> (8 - (i % 9)) * 28 }
        val h3 = FrameHasher.dHashFrom9x8(gradient)
        assertEquals(64, FrameHasher.hammingDistance(h1, h3))
        assertTrue(FrameHasher.hasMeaningfulChange(h1, h3))
        assertTrue(FrameHasher.hasMeaningfulChange(null, h1))
    }

    @Test
    fun defaultToolRegistryDeclaresValidUniqueGeminiSchemas() {
        val registry = DefaultToolRegistry.create()
        val all = registry.listAll()
        assertTrue("Expected at least 35 tools, got ${all.size}", all.size >= 35)

        val names = all.map { it.name }
        assertEquals("Tool names must be unique", names.size, names.toSet().size)

        val decls = registry.toGeminiToolsArray()
            .getJSONObject(0)
            .getJSONArray("functionDeclarations")
        assertEquals(all.size, decls.length())

        for (i in 0 until decls.length()) {
            val d = decls.getJSONObject(i)
            assertTrue(d.getString("name").isNotBlank())
            assertTrue(d.getString("description").isNotBlank())
            assertEquals("OBJECT", d.getJSONObject("parameters").getString("type"))
        }

        // Verify sensitive message draft requires explicit confirmation.
        assertEquals(ToolRiskLevel.CONFIRM_REQUIRED, registry.get("prepare_message")?.riskLevel)
    }
}
