package com.motionsalt.core

/** Pure helpers shared by the app and its tests. */
object AppInfo {
    const val BRAND = "MOTIONSALT"
    const val NAME = "MotionSalt Downscaler"
    const val DEEP_LINK_SCHEME = "motionsalt-downscaler"

    /** versionName is "<major>.<minor>.<build>"; versionCode must equal the CI build number and only ever grow. */
    fun versionLine(versionName: String, versionCode: Int): String = "$versionName (build $versionCode)"

    fun isNewer(candidateCode: Int, installedCode: Int): Boolean = candidateCode > installedCode
}
