package app.surfline.patches.premium

import app.morphe.patcher.Fingerprint
import com.android.tools.smali.dexlib2.AccessFlags

/**
 * Matches Surfline's `EntitlementsManager.getSubscriptionTier()` method (obfuscated by R8,
 * e.g. `Lw53;->e()Ltp;` in v13.3.2).
 *
 * This method inspects `ApiAuthInterface` entitlements for `"sl_premium_plus"`, `"bw_premium"`,
 * `"fs_premium"`, and `"com.surfline.android"` and returns the user's subscription tier enum.
 * Matching on these unobfuscated strings makes the fingerprint resilient across R8 builds.
 */
internal object GetSubscriptionTierFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    parameters = listOf(),
    strings = listOf("sl_premium_plus", "com.surfline.android"),
)
