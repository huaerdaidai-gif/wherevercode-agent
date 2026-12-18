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

    @Test
    fun `cross group instance id conflict poisons that instance everywhere`() {
        // 同一 instanceId 出现在两个席位组：违反全局唯一契约，
        // 两组都不当值，不能只靠组内判定放行。
        val instances = listOf(
            Instance("acct", "muse3", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 5),
            Instance("acct", "muse4", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 5),
            Instance("acct", "muse4", "phone-b", explicitlyEnabledByOwner = true, ownerSwitchSeq = 1),
        )
        assertEquals(setOf("phone-b"), DeviceDutyPolicy.resolveDutyInstanceIds(instances))
        assertFalse(DeviceDutyPolicy.isOnDuty(instances[0], instances))
        assertFalse(DeviceDutyPolicy.isOnDuty(instances[1], instances))
        assertTrue(DeviceDutyPolicy.isOnDuty(instances[2], instances))
    }

    @Test
    fun `cross account instance id conflict also poisons`() {
        val instances = listOf(
            Instance("acct-1", "muse4", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 1),
            Instance("acct-2", "muse4", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 1),
        )
        assertTrue(DeviceDutyPolicy.resolveDutyInstanceIds(instances).isEmpty())
    }

    @Test
    fun `is on duty requires account and seat to match not just instance id`() {
        val instances = listOf(
            Instance("acct", "muse4", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 1),
        )
        assertTrue(DeviceDutyPolicy.isOnDuty(instances[0], instances))
        assertFalse(
            DeviceDutyPolicy.isOnDuty(
                Instance("acct", "muse3", "phone-a", explicitlyEnabledByOwner = true, ownerSwitchSeq = 1),
                instances,
            ),
        )
    }
}
