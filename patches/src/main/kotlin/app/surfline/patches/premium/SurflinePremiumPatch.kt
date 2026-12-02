package app.surfline.patches.premium

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.shared.extractNativeLibsPatch
import app.surfline.patches.shared.Constants.COMPATIBILITY_SURFLINE
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction

/**
 * **Surfline — Premium Plus Unlock (`com.surfline.android` v13.3.2)**
 *
 * Surfline gates client-side Premium features (16-day forecasts, ad-free cams, premium UI)
 * through `EntitlementsManager.getSubscriptionTier()` (`Lw53;.e()Ltp;` in v13.3.2).
 *
 * By locating the `"sl_premium_plus"` enum value (`sget-object` in that method) and returning
 * it immediately at index `0`, all downstream entitlement checks (`isPremium()`, `isFree()`,
 * forecast day counts, ad-free flags) evaluate as **Premium Plus**.
 */
@Suppress("unused")
val surflinePremiumPatch = bytecodePatch(
    name = "Unlock Premium",
    description = "Unlocks Surfline Premium Plus client-side features (16-day forecasts, ad-free cams, premium UI).",
    default = true,
) {
    compatibleWith(COMPATIBILITY_SURFLINE)

    dependsOn(extractNativeLibsPatch)

    execute {
        val method = GetSubscriptionTierFingerprint.method
        val sgetInsn = method.implementation?.instructions?.firstOrNull {
            it.opcode == Opcode.SGET_OBJECT
        } as? ReferenceInstruction
            ?: throw PatchException("Could not locate Premium Plus enum sget-object in ${method.definingClass}#${method.name}")

        val premiumPlusEnumRef = sgetInsn.reference.toString()
        method.addInstructions(
            0,
            """
            sget-object v0, $premiumPlusEnumRef
            return-object v0
            """.trimIndent(),
        )
        println("[Surfline] Patched ${method.definingClass}#${method.name} to return $premiumPlusEnumRef")
    }
}
