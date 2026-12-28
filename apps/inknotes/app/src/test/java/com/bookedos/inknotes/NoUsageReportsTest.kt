// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.inknotes

import android.content.Context
import android.content.pm.PackageManager
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * ONNX Runtime brings usage reporting to Microsoft with it: a provider that starts it with the app, and the network
 * permissions it sends with. Checked on the merged manifest, where a library puts them back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [NoUsageReportsTest.Env::class])
class NoUsageReportsTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val info = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_PROVIDERS)

    @Test fun nothingStartsTheReporting() {
        val providers = info.providers.orEmpty().map { it.name }
        assertTrue("the merged manifest was read", providers.any { it == "androidx.startup.InitializationProvider" })
        assertEquals(emptyList<String>(), providers.filter { it.startsWith("ai.onnxruntime") })
    }

    @Test fun notesCannotGoOnline() {
        val asked = info.requestedPermissions.orEmpty().toList()
        assertTrue("the merged manifest was read", "android.permission.USE_BIOMETRIC" in asked)
        assertEquals(emptyList<String>(), asked.filter { it == "android.permission.INTERNET" || it == "android.permission.ACCESS_NETWORK_STATE" })
    }

    @Test fun theEngineIsToldNotToReport() {
        assertTrue(ctx is App)                                           // its onCreate has run
        assertEquals("1", Env.set["ORT_DISABLE_TELEMETRY"])
    }

    /** What the app put in its environment: Robolectric's own Os.setenv does nothing. */
    @Implements(Os::class)
    object Env {
        val set = HashMap<String, String>()
        @JvmStatic @Implementation fun setenv(name: String, value: String, overwrite: Boolean) { if (overwrite || name !in set) set[name] = value }
    }
}
