package app.sheinpatches.patches.shared

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

object Constants {
    /**
     * SHEIN shopping app (com.zzkko).
     *
     * No SHEIN build has been tested with this patch yet, so only the
     * "any version" target is declared and it is marked as experimental.
     * Add an exact AppTarget(version = "...") after a device test passes.
     */
    val COMPATIBILITY_SHEIN = Compatibility(
        name = "SHEIN",
        packageName = "com.zzkko",
        apkFileType = ApkFileType.APK,
        // Brand black of the SHEIN app icon.
        appIconColor = 0x000000,
        targets = listOf(
            AppTarget(
                version = null,
                isExperimental = true,
            ),
        ),
    )
}
