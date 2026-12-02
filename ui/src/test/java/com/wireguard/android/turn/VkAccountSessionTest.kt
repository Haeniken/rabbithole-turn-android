/* SPDX-License-Identifier: Apache-2.0 */
package com.wireguard.android.turn

import org.junit.Assert.*
import org.junit.Test

class VkAccountSessionTest {
    @Test fun requiresBothLoginCookiesAndExportsOnlyThoseTwo() {
        assertNull(VkAccountSession.cookiePair("remixsid=SID", "unrelated=secret"))
        assertNull(VkAccountSession.cookiePair("remixsid=", "p=LOGIN"))
        assertEquals("remixsid=SID; p=LOGIN", VkAccountSession.cookiePair("unrelated=x; remixsid=SID", "unrelated=y; p=LOGIN"))
    }

    @Test fun rejectsExpiredSessionsAndHeaderInjection() {
        assertFalse(VkAccountSession("remixsid=SID; p=LOGIN", "Chrome", 100).isUsable(100))
        assertFalse(VkAccountSession("remixsid=SID; p=LOGIN", "Chrome\r\nInjected: yes", 1000).isUsable(100))
        assertNull(VkAccountSession.cookiePair("remixsid=SID\r\nInjected: yes", "p=LOGIN"))
        assertFalse(VkAccountSession.validCookie("remixsid=SID; p=LOGIN; other=secret"))
    }

    @Test fun sessionIsReusableButNeverPrinted() {
        val session = VkAccountSession("remixsid=PRIVATE_SESSION; p=PRIVATE_LOGIN", "Chrome", 1000)
        assertTrue(session.isUsable(100))
        assertFalse(session.toString().contains("PRIVATE"))
    }
}
