package app.sheinpatches.patches.shein.coins

import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.patch
import app.sheinpatches.patches.shared.Constants.COMPATIBILITY_SHEIN

private const val EXTENSION_CLASS = "Lapp/sheinpatches/extension/shein/SheinDailyCoinsPatch;"

@Suppress("unused")
val sheinDailyCoinsPatch = patch(
    name = "Auto claim daily coins",
    description = "Claims the SHEIN daily coins reward automatically when the app opens " +
        "or after you sign in. Makes at most one claim attempt per account per day. " +
        "Stays silent when the reward is already claimed or the request fails.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_SHEIN)

    // DEX with the runtime code: lifecycle hook, account lookup, daily guard and claim request.
    extendWith("extensions/extension.mpe")

    execute {
        // Application.onCreate(Context) runs once per app process.
        // p0 is the SHEIN Application instance, which is a Context.
        SheinApplicationOnCreateFingerprint.method.addInstruction(
            0,
            "invoke-static { p0 }, $EXTENSION_CLASS->install(Landroid/content/Context;)V",
        )
    }
}
