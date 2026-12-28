package com.ogh.app.oauth

/**
 * Models Android's SharedPreferences: every edit is applied in memory first, even when its
 * commit then fails, and each successful commit writes the whole in-memory state to disk.
 * [restarted] is a new process reading only what reached disk.
 */
internal class FakeTokenStorage(onDisk: Map<String, String> = emptyMap()) : TokenStorage {
    private val disk = onDisk.toMutableMap()
    private val memory = onDisk.toMutableMap()
    var failEncryption = false
    /** How many of the next commits fail. */
    var commitsToFail = 0
    /** Runs at the start of each commit, to act while a write is in progress. */
    var beforeCommit: (() -> Unit)? = null

    fun restarted() = FakeTokenStorage(disk)

    fun keys(): Set<String> = disk.keys

    override fun writeAll(values: Map<String, String?>): Boolean {
        if (failEncryption) throw IllegalStateException("Test encryption error")
        for ((name, value) in values) {
            if (value == null) memory.remove(name) else memory[name] = value
        }
        return commit()
    }

    override fun read(name: String): String? = memory[name]

    override fun removeAll(names: List<String>): Boolean {
        names.forEach(memory::remove)
        return commit()
    }

    private fun commit(): Boolean {
        beforeCommit?.invoke()
        if (commitsToFail > 0) {
            commitsToFail -= 1
            return false
        }
        disk.clear()
        disk.putAll(memory)
        return true
    }
}

/** Discards token store logging in tests. */
internal object SilentTokenLog : TokenLog {
    override fun info(message: String) = Unit
    override fun error(message: String, error: Throwable) = Unit
}
