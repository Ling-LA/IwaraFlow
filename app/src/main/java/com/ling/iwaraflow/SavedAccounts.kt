package com.ling.iwaraflow

import org.json.JSONArray
import org.json.JSONObject

/** The picker receives only public metadata. No password, email or access token is stored here. */
internal class SavedAccounts(private val session: SecureSessionStore) {
    fun persistent() = session.isEncrypted()

    private fun entries(): List<JSONObject> {
        val list = runCatching { JSONArray(session.secret(KEY) ?: "[]") }.getOrNull() ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }.filter {
            it.optString("id").isNotBlank() && it.optString("refresh").isNotBlank()
        }
    }

    fun list(): List<IwaraAuthor> = synchronized(SecureSessionStore.accountLock) {
        entries().map { IwaraAuthor(it.getString("id"), it.optString("name"), it.optString("username"),
            avatarUrl = it.optString("avatar")) }
    }

    fun token(id: String): String? = synchronized(SecureSessionStore.accountLock) {
        entries().firstOrNull { it.optString("id") == id }?.optString("refresh")
    }

    fun remember(author: IwaraAuthor, refresh: String) = synchronized(SecureSessionStore.accountLock) {
        require(author.id.isNotBlank() && refresh.isNotBlank())
        val newest = JSONObject().put("id", author.id).put("name", author.name).put("username", author.username)
            .put("avatar", author.avatarUrl).put("refresh", refresh)
        write(listOf(newest) + entries().filterNot { it.optString("id") == author.id })
    }

    fun forget(id: String) = synchronized(SecureSessionStore.accountLock) {
        write(entries().filterNot { it.optString("id") == id })
    }

    private fun write(items: List<JSONObject>) {
        session.putSecret(KEY, if (items.isEmpty()) null else JSONArray(items).toString())
    }

    private companion object { const val KEY = "remembered_accounts" }
}
