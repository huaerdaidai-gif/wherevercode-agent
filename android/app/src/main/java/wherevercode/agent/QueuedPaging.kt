package wherevercode.agent

/** Returns (items, complete). A page failure keeps fetched items but complete=false, never silent-empty. */
fun <T> collectQueuedPages(pageSize: Int = 50, fetch: (Int) -> List<T>): Pair<List<T>, Boolean> {
    val all = mutableListOf<T>(); var off = 0
    while (true) {
        val page = try { fetch(off) } catch (e: Exception) { return Pair(all, false) }
        if (page.isEmpty()) return Pair(all, true)
        all += page
        if (page.size < pageSize) return Pair(all, true)
        off += pageSize
    }
}
