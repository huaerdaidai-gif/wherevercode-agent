package wherevercode.agent.core.agent

/**
 * 设备当值核对阶段 A 地基（任务 13aee189，2026-12-18）。
 *
 * 口径：只认机主（Funk）显式切换当值、默认不当值、
 * 一账号一席位多实例只有一台当值。纯 JVM 逻辑，不接线：
 * 显式切换的来源校验（机主身份）由接线层负责，本文件只判定
 * 「给定显式切换记录后，哪台实例当值」，歧义时不猜（无人当值）。
 */
object DeviceDutyPolicy {

    data class Instance(
        val accountId: String,
        val seatId: String,
        val instanceId: String,
        /** 是否有机主显式切换当值的记录；默认 false（默认不当值）。 */
        val explicitlyEnabledByOwner: Boolean = false,
        /**
         * 机主显式切换的单调序号；序号越大越新。
         * 仅 explicitlyEnabledByOwner=true 时有意义。
         */
        val ownerSwitchSeq: Long = 0L,
    )

    /**
     * 返回当值实例 id 集合：每个 (accountId, seatId) 至多一台。
     * - 无显式切换记录：该席位无人当值（默认不当值）。
     * - 多台显式记录：序号最大者当值；最大序号并列（歧义）则无人当值，不猜。
     * - 账号/席位/实例 id 为空的记录直接忽略，不参与判定。
     */
    fun resolveDutyInstanceIds(instances: List<Instance>): Set<String> {
        val valid = instances.filter {
            it.accountId.isNotBlank() && it.seatId.isNotBlank() && it.instanceId.isNotBlank()
        }
        val duty = mutableSetOf<String>()
        valid.groupBy { it.accountId to it.seatId }.values.forEach { group ->
            val explicit = group.filter { it.explicitlyEnabledByOwner }
            if (explicit.isEmpty()) return@forEach
            val maxSeq = explicit.maxOf { it.ownerSwitchSeq }
            val winners = explicit.filter { it.ownerSwitchSeq == maxSeq }
                .map { it.instanceId }.distinct()
            if (winners.size == 1) duty += winners.single()
            // 并列歧义：无人当值，等机主再次显式切换，不猜。
        }
        return duty
    }

    fun isOnDuty(instance: Instance, instances: List<Instance>): Boolean =
        instance.instanceId.isNotBlank() &&
            instance.instanceId in resolveDutyInstanceIds(instances)
}
