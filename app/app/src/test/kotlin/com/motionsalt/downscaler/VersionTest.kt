package com.motionsalt.downscaler

import org.junit.Assert.assertTrue
import org.junit.Test

class VersionTest {
    @Test fun versionIsDottedAndCodePositive() {
        assertTrue(BuildConfig.VERSION_NAME.matches(Regex("\\d+\\.\\d+\\.\\d+")))
        assertTrue(BuildConfig.VERSION_CODE >= 1)
    }
}
