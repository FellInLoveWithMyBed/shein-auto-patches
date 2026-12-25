package app.sheinpatches.patches.shein.coins

import app.morphe.patcher.Fingerprint

/**
 * The SHEIN Application class, as declared in `AndroidManifest.xml`.
 */
private const val SHEIN_APPLICATION = "Lcom/zzkko/app/ZzkkoApplication;"

/**
 * Known base classes of the SHEIN Application class.
 *
 * In SHEIN 15.8.2, `ZzkkoApplication` directly extends
 * `com.google.android.play.core.splitcompat.SplitCompatApplication`,
 * which extends `android.app.Application`.
 * Other versions may extend `Application` or `MultiDexApplication` directly.
 */
private val APPLICATION_BASES = setOf(
    "Landroid/app/Application;",
    "Landroidx/multidex/MultiDexApplication;",
    "Lcom/google/android/play/core/splitcompat/SplitCompatApplication;",
)

/**
 * Finds `ZzkkoApplication.onCreate()`.
 *
 * The fingerprint matches the app class by its manifest name, or any class
 * that directly extends a known Application base class. The method must be
 * `onCreate()` with no parameters and return type `void`. That hook runs
 * when the app process starts, which is when the user opens the app.
 *
 * If SHEIN moves its initialization out of `Application.onCreate` or renames
 * the class and changes its parent, this fingerprint stops matching and the
 * patch reports a failed match instead of silently doing nothing.
 */
internal object SheinApplicationOnCreateFingerprint : Fingerprint(
    name = "onCreate",
    returnType = "V",
    parameters = emptyList(),
    custom = { _, classDef ->
        classDef.type == SHEIN_APPLICATION || classDef.superclass in APPLICATION_BASES
    },
)
