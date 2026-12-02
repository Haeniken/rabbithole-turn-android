/* SPDX-License-Identifier: Apache-2.0 */
package com.wireguard.android.turn

import android.content.Context
import com.wireguard.android.util.SecureFileStore
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Session credentials stay in Keystore-encrypted, non-backed-up app storage. */
class VkAccountStore(context: Context) {
    private val file = File(context.applicationContext.noBackupFilesDir, "vk-account.session")
    private val protectedFiles = SecureFileStore(context)

    fun load(): VkAccountSession? = synchronized(LOCK) {
        if (!file.isFile) return@synchronized null
        try {
            if (file.length() > 32768) return@synchronized null
            val read = protectedFiles.read(file)
            if (!read.encrypted) return@synchronized null
            decode(read.bytes.toString(Charsets.UTF_8)).takeIf { it.isUsable() }
        } catch (_: Exception) {
            null // Never report the ciphertext, cookie, or VK response in logs.
        }
    }

    fun save(session: VkAccountSession) = synchronized(LOCK) {
        require(session.isUsable()) { "Invalid VK session" }
        protectedFiles.write(file, encode(session).toByteArray(Charsets.UTF_8))
    }

    fun clear() = synchronized(LOCK) {
        if (file.exists() && !file.delete()) throw IOException("Unable to remove VK session")
    }

    companion object {
        private val LOCK = Any()
        fun encode(session: VkAccountSession): String = JSONObject()
            .put("cookie", session.cookie).put("user_agent", session.userAgent)
            .put("expires_at", session.expiresAt).toString()
        fun decode(json: String): VkAccountSession {
            require(json.length <= 32768) { "VK session is too large" }
            val value = JSONObject(json)
            return VkAccountSession(value.getString("cookie"), value.getString("user_agent"), value.getLong("expires_at"))
        }
    }
}
