package com.venturewatch.companion.data

/** Stores small secrets (the HA token) encrypted at rest. Values never appear in logs or toString. */
interface SecretStore {
    suspend fun put(name: String, value: String)

    suspend fun get(name: String): String?

    suspend fun remove(name: String)
}
