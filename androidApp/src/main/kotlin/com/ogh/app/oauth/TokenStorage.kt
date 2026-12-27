package com.ogh.app.oauth

/** Encrypted storage for OAuth account fields. */
internal interface TokenStorage {
    /**
     * Writes every value, removing names whose value is null, in one change that is on disk when
     * this returns true. Nothing is changed when it returns false.
     */
    fun writeAll(values: Map<String, String?>): Boolean

    fun read(name: String): String?

    /** Removes the names in one change that is on disk when this returns true. */
    fun removeAll(names: List<String>): Boolean
}
