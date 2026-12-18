package wherevercode.agent.core.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.core.agent.DeviceDutyPolicy.Instance

class DeviceDutyPolicyTest {

    @Test
    fun `default is nobody on duty`() {
        val instances = listOf(
            Instance("acct", "muse4", "phone-a"),
            Instance("acct", "muse4", "phone-b"),
        )
        assertTrue(DeviceDutyPolicy.resolveDutyInstanceIds(instances).isEmpty())
        assertFalse(DeviceDutyPolicy.isOnDuty(instances[0], instances))
    }

    @Test
    fun `only explicit owner switch puts one instance on duty`() {
        val instances = listOf(
            Instance("acct", "muse4", "phone-a"),
            Instance("acct", "muse4", "phone-b", explicitlyEnabledByOwner = true, ownerSwitchSeq = 1),
        )
        assertEquals(setOf("phone-b"), DeviceDutyPolicy.resolveDutyInstanceIds(instances))
    }

    @Test
    fun `newer explicit switch wins over older`() {
        val instances = listOf(
            Instance("acct", "muse4", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 1),
            Instance("acct", "muse4", "phone-b", explicitlyEnabledByOwner = true, ownerSwitchSeq = 2),
        )
        assertEquals(setOf("phone-b"), DeviceDutyPolicy.resolveDutyInstanceIds(instances))
    }

    @Test
    fun `tied explicit switches are ambiguous and nobody is on duty`() {
        val instances = listOf(
            Instance("acct", "muse4", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 3),
            Instance("acct", "muse4", "phone-b", explicitlyEnabledByOwner = true, ownerSwitchSeq = 3),
        )
        assertTrue(DeviceDutyPolicy.resolveDutyInstanceIds(instances).isEmpty())
    }

    @Test
    fun `different seats resolve independently`() {
        val instances = listOf(
            Instance("acct", "muse3", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 1),
            Instance("acct", "muse4", "phone-b", explicitlyEnabledByOwner = true, ownerSwitchSeq = 1),
        )
        assertEquals(
            setOf("phone-a", "phone-b"),
            DeviceDutyPolicy.resolveDutyInstanceIds(instances),
        )
    }

    @Test
    fun `blank identity records are ignored`() {
        val instances = listOf(
            Instance("", "muse4", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 9),
            Instance("acct", "muse4", "", explicitlyEnabledByOwner = true, ownerSwitchSeq = 9),
        )
        assertTrue(DeviceDutyPolicy.resolveDutyInstanceIds(instances).isEmpty())
    }
}
