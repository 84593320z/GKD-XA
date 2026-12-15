package li.gkd.app.priv

import org.junit.Assert.assertEquals
import org.junit.Test

class PrivilegeServiceStatusTest {
    @Test
    fun liveServerRequiresTheMatchingCapabilityContext() {
        assertEquals(PrivilegeServiceStatus.Connecting, resolvePrivilegeServiceStatus("a", null, null, true))
        assertEquals(PrivilegeServiceStatus.Connecting, resolvePrivilegeServiceStatus("a", "old", null, true))
        assertEquals(PrivilegeServiceStatus.Connected, resolvePrivilegeServiceStatus("a", "a", null, true))
    }

    @Test
    fun exhaustedInitializationReportsLossAndNewServerDoesNotInheritFailure() {
        assertEquals(PrivilegeServiceStatus.DisconnectedDesired, resolvePrivilegeServiceStatus("a", null, "a", true))
        assertEquals(PrivilegeServiceStatus.Connecting, resolvePrivilegeServiceStatus("b", null, "a", true))
        assertEquals(PrivilegeServiceStatus.Connected, resolvePrivilegeServiceStatus("a", "a", "a", true))
    }

    @Test
    fun aQueuedDesiredFlagUpdateDoesNotHideALiveContextOrPretendABindHasFinished() {
        assertEquals(PrivilegeServiceStatus.Connecting, resolvePrivilegeServiceStatus("a", null, null, false))
        assertEquals(PrivilegeServiceStatus.Connected, resolvePrivilegeServiceStatus("a", "a", null, false))
    }

    @Test
    fun nullServerNeverUsesTheOldContextAndHonorsUserIntent() {
        assertEquals(PrivilegeServiceStatus.DisconnectedDesired, resolvePrivilegeServiceStatus(null, "old", null, true))
        assertEquals(PrivilegeServiceStatus.Disconnected, resolvePrivilegeServiceStatus(null, "old", null, false))
        assertEquals(PrivilegeServiceStatus.Disconnected, resolvePrivilegeServiceStatus("a", null, "a", false))
    }
}
