# Surfline (`com.surfline.android`)

## Target Info
- **Package**: `com.surfline.android`
- **Target Version**: `13.3.2`
- **Bundle Type**: `.apkm` (multi-split bundle: `base.apk` + `split_config.arm64_v8a.apk` + density + locale splits)

## How the Patch Works
Surfline is a native Kotlin/Android app that manages Premium / Premium Plus entitlements through its internal `EntitlementsManager` (`Lw53;` in v13.3.2).

1. **`GetSubscriptionTierFingerprint`** matches `EntitlementsManager.getSubscriptionTier()` (`Lw53;.e()Ltp;` in v13.3.2) using unobfuscated entitlement strings (`"sl_premium_plus"`, `"com.surfline.android"`).
2. **`surflinePremiumPatch`** locates the `sget-object` instruction for the `"sl_premium_plus"` enum (`Ltp;.a:Ltp;` in v13.3.2) and returns it immediately at index `0`, causing `isPremium()`, `isFree()`, forecast day-count checks, and ad-free flags to evaluate as **Premium Plus**.
3. **`extractNativeLibsPatch`** sets `android:extractNativeLibs="true"` in `AndroidManifest.xml` for 16 KB page-size device compatibility.

## Local Patch & Install
```bash
# Drop the .apkm into apps/surfline/apks/ (or pass --input /path/to/surfline.apkm)
./scripts/patch-app.sh surfline --install
```

## Updating for a New Surfline Version
1. Update `TARGET_VERSION` in `patches/src/main/kotlin/app/surfline/patches/shared/Constants.kt`.
2. Run `./scripts/patch-app.sh surfline --input /path/to/new_surfline.apkm` — because `GetSubscriptionTierFingerprint` matches unobfuscated strings, it survives R8 class/method renaming.
