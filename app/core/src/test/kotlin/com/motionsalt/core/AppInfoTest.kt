package com.motionsalt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppInfoTest {
    @Test fun versionLineShowsNameAndCode() = assertEquals("1.0.7 (build 7)", AppInfo.versionLine("1.0.7", 7))
    @Test fun versionCodesOnlyGrow() { assertTrue(AppInfo.isNewer(8, 7)); assertFalse(AppInfo.isNewer(7, 7)); assertFalse(AppInfo.isNewer(6, 7)) }
}
