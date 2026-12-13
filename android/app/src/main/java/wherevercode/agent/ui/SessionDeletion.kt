package wherevercode.agent.ui

/**
 * 会话删除的结果判定（双端同口径，iOS LocalChatModel 对应逻辑）：
 * 删除必须真删并复核——存储抛错或删后记录仍在，一律 FAILED，
 * 调用方不得报「已删除」、不得切走当前会话、不得清快照假装
 * 删掉。记录本来就不在是 ALREADY_GONE，与失败分开报。
 */
enum class SessionDeletionOutcome {
    DELETED,
    ALREADY_GONE,
    FAILED,
}

object SessionDeletion {

    /**
     * Delete every id via [deleteOne] (returns true when a row was
     * actually removed), then verify with [stillExists]. Any
     * exception, or any id still existing afterwards, is FAILED —
     * even if some ids were removed along the way.
     */
    fun deleteAll(
        ids: List<String>,
        deleteOne: (String) -> Boolean,
        stillExists: (String) -> Boolean,
    ): SessionDeletionOutcome {
        var removedAny = false
        var failed = false
        for (id in ids.distinct()) {
            try {
                if (deleteOne(id)) removedAny = true
            } catch (_: Exception) {
                failed = true
            }
        }
        for (id in ids.distinct()) {
            val exists = try {
                stillExists(id)
            } catch (_: Exception) {
                // Cannot verify = cannot claim success.
                true
            }
            if (exists) failed = true
        }
        return when {
            failed -> SessionDeletionOutcome.FAILED
            removedAny -> SessionDeletionOutcome.DELETED
            else -> SessionDeletionOutcome.ALREADY_GONE
        }
    }
}
