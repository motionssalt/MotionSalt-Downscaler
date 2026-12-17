package com.motionsalt.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SavePolicyTest {
    @Test fun videoGoesToMoviesFolderAndOthersToDownloadsOnAndroid10Plus() {
        for (sdk in listOf(29, 30, 33, 34, 35, 37)) {
            val v = (SavePolicy.evaluateWrite(sdk, false, "video/x-matroska", "a.mkv") as StorageReadiness.Ready).plan
            assertEquals(SaveTarget.MediaStoreMedia, v.target)
            assertEquals("Movies/MotionSalt Downscaler", v.displayPath)
            val z = (SavePolicy.evaluateWrite(sdk, false, "application/octet-stream", "a.bin") as StorageReadiness.Ready).plan
            assertEquals(SaveTarget.MediaStoreDownloads, z.target)
            assertEquals("Download/MotionSalt Downscaler", z.displayPath)
            val srt = (SavePolicy.evaluateWrite(sdk, false, "application/x-subrip", "a.srt") as StorageReadiness.Ready).plan
            assertEquals(SaveTarget.MediaStoreDownloads, srt.target)
        }
    }

    @Test fun oldAndroidNeedsLegacyWritePermission() {
        assertTrue(SavePolicy.evaluateWrite(28, false) is StorageReadiness.NeedsFix)
        assertEquals(SaveTarget.LegacyMedia, ((SavePolicy.evaluateWrite(28, true)) as StorageReadiness.Ready).plan.target)
    }

    @Test fun requestsOnlyVideoMediaPermissionNeverAllFiles() {
        assertEquals(listOf("android.permission.READ_MEDIA_VIDEO"), SavePolicy.requiredPermissionsForApi(34))
        assertEquals(listOf("android.permission.READ_EXTERNAL_STORAGE"), SavePolicy.requiredPermissionsForApi(30))
        for (sdk in listOf(26, 29, 33, 35)) {
            assertFalse(SavePolicy.requiredPermissionsForApi(sdk).any { it.contains("MANAGE_EXTERNAL_STORAGE") || it.contains("IMAGES") })
        }
    }

    @Test fun mediaAccessStatusPerApi() {
        assertEquals(MediaAccessStatus.Granted, SavePolicy.evaluateMediaAccess(34, true, false, false, false, false))
        assertEquals(MediaAccessStatus.Limited, SavePolicy.evaluateMediaAccess(34, false, false, true, false, false))
        assertEquals(MediaAccessStatus.Denied, SavePolicy.evaluateMediaAccess(33, false, false, false, false, false))
        assertEquals(MediaAccessStatus.Granted, SavePolicy.evaluateMediaAccess(31, false, false, false, true, false))
    }

    @Test fun uniqueNamesNeverOverwrite() {
        assertEquals("a.mkv", SavePolicy.uniqueFileName("a.mkv", emptySet()))
        assertEquals("a (1).mkv", SavePolicy.uniqueFileName("a.mkv", setOf("a.mkv")))
        assertEquals("a (2).mkv", SavePolicy.uniqueFileName("a.mkv", setOf("a.mkv", "a (1).mkv")))
    }

    @Test fun spaceCheckKeepsAMargin() {
        assertFalse(SavePolicy.hasEnoughSpace(100L, 100L))
        assertTrue(SavePolicy.hasEnoughSpace(200L * 1024 * 1024, 100L * 1024 * 1024))
    }
}
