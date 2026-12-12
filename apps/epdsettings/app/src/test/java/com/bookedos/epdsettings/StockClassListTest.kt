// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import android.content.pm.ApplicationInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class StockClassListTest {
    @Test
    fun preinstalledAndUpdatedSystemAppsAreListedSortedOnce() {
        val apps = listOf("com.example.user" to 0, "com.example.sys" to ApplicationInfo.FLAG_SYSTEM,
            "com.example.updated" to (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP),
            "com.example.onlyupdated" to ApplicationInfo.FLAG_UPDATED_SYSTEM_APP, "com.example.sys" to ApplicationInfo.FLAG_SYSTEM)
        assertEquals("com.example.onlyupdated\ncom.example.sys\ncom.example.updated\n", StockClassList.text(apps))
        assertEquals("", StockClassList.text(listOf("com.example.user" to 0)))
    }
}
