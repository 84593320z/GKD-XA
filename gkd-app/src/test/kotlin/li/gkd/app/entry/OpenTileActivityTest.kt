package li.gkd.app.entry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OpenTileActivityTest {
    @Test
    fun foreignComponentIsNotQueried() {
        var lookupCalls = 0

        val uri = resolveTileUri(
            componentPackageName = "foreign.package",
            appPackageName = "li.songe.gkdx",
            hasExistingIntentData = false,
        ) {
            lookupCalls += 1
            "gkd://tile"
        }

        assertNull(uri)
        assertEquals(0, lookupCalls)
    }

    @Test
    fun inaccessibleServiceLookupReturnsNull() {
        val uri = resolveTileUri(
            componentPackageName = "li.songe.gkdx",
            appPackageName = "li.songe.gkdx",
            hasExistingIntentData = false,
        ) {
            throw SecurityException("service lookup denied")
        }

        assertNull(uri)
    }

    @Test
    fun missingServiceMetadataReturnsNull() {
        val uri = resolveTileUri(
            componentPackageName = "li.songe.gkdx",
            appPackageName = "li.songe.gkdx",
            hasExistingIntentData = false,
        ) {
            null
        }

        assertNull(uri)
    }

    @Test
    fun ownSystemTileUriIsResolvedWhenIntentHasNoData() {
        val uri = resolveTileUri(
            componentPackageName = "li.songe.gkdx",
            appPackageName = "li.songe.gkdx",
            hasExistingIntentData = false,
        ) {
            "gkd://tile"
        }

        assertEquals("gkd://tile", uri)
    }

    @Test
    fun existingIntentDataPreventsLookup() {
        var lookupCalls = 0

        val uri = resolveTileUri(
            componentPackageName = "li.songe.gkdx",
            appPackageName = "li.songe.gkdx",
            hasExistingIntentData = true,
        ) {
            lookupCalls += 1
            "gkd://tile"
        }

        assertNull(uri)
        assertEquals(0, lookupCalls)
    }
}
