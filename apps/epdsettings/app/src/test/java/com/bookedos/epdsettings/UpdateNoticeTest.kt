// SPDX-License-Identifier: AGPL-3.0-only
package com.bookedos.epdsettings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.net.URLClassLoader

class UpdateNoticeTest {
    private val name = "com.bookedos.epdsettings.UpdateNotice"

    /** The class as a newly started process has it: loaded afresh, sharing nothing with any other. */
    private fun fresh(): Class<*> {
        val paths = System.getProperty("java.class.path")!!.split(java.io.File.pathSeparator).map { java.io.File(it).toURI().toURL() }.toTypedArray()
        val own = object : URLClassLoader(paths, javaClass.classLoader) {
            override fun loadClass(n: String, resolve: Boolean): Class<*> =
                if (n == name) findLoadedClass(n) ?: findClass(n) else super.loadClass(n, resolve)
        }
        return Class.forName(name, true, own)
    }

    private fun last(c: Class<*>): Any? = c.getMethod("last").invoke(c.getField("INSTANCE").get(null))

    /** 2027-01-02: an update finished by a restart was still announced the first time the panel opened after it. */
    @Test fun anAnswerFromBeforeARestartIsGoneAfterIt() {
        val before = fresh()
        before.getDeclaredField("kept").apply { isAccessible = true }.set(null, "BookedOS 1.1.17 is available")
        assertEquals("BookedOS 1.1.17 is available", last(before))
        assertEquals("", last(fresh()))
        val text = java.io.File("src/main/java/com/bookedos/epdsettings/UpdateNotice.kt").readText()
        assertFalse("the line is never written to disk", "SharedPreferences" in text || "java.io" in text)
    }
}
