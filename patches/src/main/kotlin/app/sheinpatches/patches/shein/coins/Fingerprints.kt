package app.sheinpatches.patches.shein.coins

import app.morphe.patcher.Fingerprint

/**
 * Finds the SHEIN Application class (`<init>` is excluded because [name] is set to `onCreate`).
 *
 * The class and method names of the SHEIN app are obfuscated, but the Android
 * framework contract is not: the app's Application class extends
 * `android.app.Application` and overrides `onCreate()` with no parameters and
 * return type `void`. That hook runs when the app process starts, which is when
 * the user opens the app. It does not depend on any obfuscated name.
 *
 * If SHEIN moves its initialization out of `Application.onCreate` in a future
 * release, this fingerprint stops matching and the patch reports a failed match
 * instead of silently doing nothing.
 */
internal object SheinApplicationOnCreateFingerprint : Fingerprint(
    name = "onCreate",
    returnType = "V",
    parameters = emptyList(),
    superclass = "Landroid/app/Application;",
)
