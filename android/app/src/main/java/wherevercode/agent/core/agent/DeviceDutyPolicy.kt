package wherevercode.agent.core.agent

/**
 * 设备当值核对阶段 A 地基（任务 13aee189，2026-12-18；第 2 轮按
 * GPT 初审补跨组 instanceId 冲突负例）。
 *
 * 口径：只认机主（Funk）显式切换当值、默认不当值、
 * 一账号一席位多实例只有一台当值。纯 JVM 逻辑，**尚未接线**：
 * 显式切换的来源校验（机主身份）由接线层负责，本文件只判定
 * 「给定显式切换记录后，哪台实例当值」，歧义时不猜（无人当值）。
 *
 * 全局唯一契约：instanceId 必须全局唯一（跨账号、跨席位）。同一
 * instanceId 出现在多个 (accountId, seatId) 组即视为坏数据/冲突，
 * 该 instanceId 在所有组都不当值——不能靠组内判定把它放行，
 * 否则两组会同时认为「这台设备」当值。接线层生成 instanceId 时
 * 必须保证全局唯一（如设备级 UUID），本策略负责冲突时 fail-closed。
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
     * 每个 (accountId, seatId) 的当值实例（至多一台）：
     * - 无显式切换记录：该席位无人当值（默认不当值）。
     * - 多台显式记录：序号最大者当值；最大序号并列（歧义）则
     *   无人当值，不猜。
     * - 跨组 instanceId 冲突：该 instanceId 全部作废，见类注释
     *   的全局唯一契约。
     * - 账号/席位/实例 id 为空的记录直接忽略，不参与判定。
     */
    fun resolveDutyInstances(
        instances: List<Instance>,
    ): Map<Pair<String, String>, Instance> {
        val valid = instances.filter {
            it.accountId.isNotBlank() && it.seatId.isNotBlank() && it.instanceId.isNotBlank()
        }
        val groupsByInstanceId = valid.groupBy { it.instanceId }
            .mapValues { (_, records) ->
                records.map { it.accountId to it.seatId }.distinct()
            }
        val conflictedIds = groupsByInstanceId
            .filterValues { it.size > 1 }
            .keys
        val duty = mutableMapOf<Pair<String, String>, Instance>()
        valid.filter { it.instanceId !in conflictedIds }
            .groupBy { it.accountId to it.seatId }
            .forEach { (group, records) ->
                val explicit = records.filter { it.explicitlyEnabledByOwner }
                if (explicit.isEmpty()) return@forEach
                val maxSeq = explicit.maxOf { it.ownerSwitchSeq }
                val winners = explicit.filter { it.ownerSwitchSeq == maxSeq }
                    .distinctBy { it.instanceId }
                if (winners.size == 1) duty[group] = winners.single()
                // 并列歧义：无人当值，等机主再次显式切换，不猜。
            }
        return duty
    }

    /** 当值 instanceId 集合（resolveDutyInstances 的投影）。 */
    fun resolveDutyInstanceIds(instances: List<Instance>): Set<String> =
        resolveDutyInstances(instances).values.map { it.instanceId }.toSet()

    /**
     * 该实例是否当值：账号、席位、instanceId 三者都必须与当值记录
     * 一致——只对 instanceId 会让跨组同名记录误判当值。
     */
    fun isOnDuty(instance: Instance, instances: List<Instance>): Boolean {
        val winner = resolveDutyInstances(instances)[
            instance.accountId to instance.seatId
        ] ?: return false
        return winner.instanceId == instance.instanceId &&
            instance.instanceId.isNotBlank()
    }
}
