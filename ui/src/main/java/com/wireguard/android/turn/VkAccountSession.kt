/* SPDX-License-Identifier: Apache-2.0 */
package com.wireguard.android.turn

/** Values are deliberately never included in toString or connection exports. */
class VkAccountSession(val cookie: String, val userAgent: String, val expiresAt: Long) {
    fun isUsable(now: Long = System.currentTimeMillis()): Boolean =
        expiresAt > now && validCookie(cookie) && userAgent.isNotBlank() &&
            userAgent.length <= 1024 && userAgent.none { it == '\r' || it == '\n' }

    override fun toString() = "VkAccountSession(redacted)"

    companion object {
        private val valuePattern = Regex("[A-Za-z0-9._~%+\\-/=]{1,8192}")

        fun cookiePair(sessionCookies: String?, loginCookies: String?): String? {
            fun value(header: String?, name: String): String? = header.orEmpty().split(';')
                .map { it.trim().split('=', limit = 2) }
                .firstOrNull { it.size == 2 && it[0] == name }
                ?.get(1)?.takeIf { valuePattern.matches(it) }
            val sid = value(sessionCookies, "remixsid") ?: return null
            val p = value(loginCookies, "p") ?: return null
            return "remixsid=$sid; p=$p"
        }

        fun validCookie(header: String): Boolean = cookiePair(header, header) == header
    }
}
