package li.gkd.app.feature.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseTextBlocksTest {
    @Test
    fun preservesNoticesIncludingSupplementaryCharactersAndLongLines() {
        val text = "a".repeat(4095) + "\uD834\uDD1E" + "b".repeat(4100) + "\r\n版权\n".repeat(3000)
        val blocks = licenseTextBlocks(text)
        assertTrue(blocks.all { it.length in 1..4096 && !it.last().isHighSurrogate() })
        assertEquals(text, blocks.joinToString(""))
        assertTrue(licenseTextBlocks("").isEmpty())
    }
}
