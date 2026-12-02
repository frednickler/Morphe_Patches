package app.swellnet.patches.premium

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.util.cloneMutable
import app.swellnet.patches.shared.Constants.COMPATIBILITY_SWELLNET

/**
 * **Swellnet — Premium / Swellnet Pro Unlock (`com.app.swellnet` v5.3.1)**
 *
 * Swellnet is built on React Native (Hermes bytecode) and checks subscription entitlements via
 * RevenueCat (`react-native-purchases` -> `RNPurchasesModule` -> `CommonKt` -> `CustomerInfoFactory`).
 * Rather than patching compiled Hermes bytecode, this patch intercepts all three Java/Kotlin layers
 * of the RevenueCat stack:
 *
 * 1. **Core JSON Layer (`CustomerInfoFactory`)**:
 *    Injects active `"Swellnet Pro"` / `"swellnet_pro"` / `"pro"` / `"premium"` entitlements and
 *    a `"swellnet_pro_yearly"` subscription expiring in `2099-01-01T00:00:00Z` into both
 *    `buildCustomerInfo(JSONObject, ...)` and `buildCustomerInfo(HTTPResult)`.
 * 2. **Hybrid Common Layer (`CommonKt`)**:
 *    Short-circuits `getCustomerInfo`, `restorePurchases`, `logIn`, `logOut`, `syncPurchases`,
 *    `getOfferings`, `syncAttributesAndOfferingsIfNeeded`, `getCurrentOfferingForPlacement`,
 *    `canMakePayments`, `purchasePackage`, `purchaseProduct`, and `purchaseSubscriptionOption`
 *    so React Native receives consistent, valid entitlement & offering maps immediately.
 * 3. **React Native Promise Layer (`RNPurchasesModule`)**:
 *    Directly converts synthesized Java `HashMap` payloads into `WritableNativeMap` via
 *    `Arguments.makeNativeMap(...)` and resolves the JS `Promise` on `getCustomerInfo`,
 *    `restorePurchases`, `purchasePackage`, `purchaseProduct`, and `purchaseSubscriptionOption`.
 *
 * See `apps/swellnet/README.md` for architecture notes and version-update instructions.
 */
@Suppress("unused")
val swellnetPremiumPatch = bytecodePatch(
    name = "Unlock Premium",
    description = "Unlocks Swellnet Pro / Premium surf forecasts, high-definition camera feeds, and removes ads.",
    default = true
) {
    compatibleWith(COMPATIBILITY_SWELLNET)

    execute {
        // -------------------------------------------------------------------
        // Layer 1: CustomerInfoFactory JSON mutation
        // -------------------------------------------------------------------
        CustomerInfoFactoryBuildFingerprint.method.addInstructionsWithLabels(
            0,
            """
            move-object/from16 v2, p1
            ${buildCustomerInfoJsonMutationSmali("v2")}
            """.trimIndent()
        )

        BuildHttpResultFingerprint.method.addInstructionsWithLabels(
            0,
            """
            invoke-virtual {p1}, Lcom/revenuecat/purchases/common/networking/HTTPResult;->getBody()Lorg/json/JSONObject;
            move-result-object v2
            ${buildCustomerInfoJsonMutationSmali("v2")}
            """.trimIndent()
        )

        // -------------------------------------------------------------------
        // Layer 2: CommonKt static bridge overrides
        // -------------------------------------------------------------------
        patchExpandedMethod(GetCustomerInfoBridgeFingerprint) { buildFakeCustomerInfoOnResultSmali("p0") }
        patchExpandedMethod(RestorePurchasesBridgeFingerprint) { buildFakeCustomerInfoOnResultSmali("p0") }
        patchExpandedMethod(LogInBridgeFingerprint) { buildFakeCustomerInfoOnResultSmali("p1") }
        patchExpandedMethod(LogOutBridgeFingerprint) { buildFakeCustomerInfoOnResultSmali("p0") }
        patchExpandedMethod(SyncPurchasesBridgeFingerprint) { buildFakeCustomerInfoOnResultSmali("p0") }

        patchExpandedMethod(GetOfferingsBridgeFingerprint) { buildFakeOfferingsOnResultSmali("p0") }
        patchExpandedMethod(SyncAttributesBridgeFingerprint) { buildFakeOfferingsOnResultSmali("p0") }
        patchExpandedMethod(GetCurrentOfferingForPlacementBridgeFingerprint) {
            buildFakeCurrentOfferingForPlacementSmali("p1")
        }

        patchExpandedMethod(CanMakePaymentsBridgeFingerprint) {
            """
            sget-object v0, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;
            move-object/from16 v1, p2
            invoke-interface {v1, v0}, Lcom/revenuecat/purchases/hybridcommon/OnResultAny;->onReceived(Ljava/lang/Object;)V
            return-void
            """.trimIndent()
        }

        // Static methods: parameter registers start at p0, so the last parameter (OnResult) is p{size - 1}.
        patchExpandedMethod(PurchasePackageBridgeFingerprint) { method ->
            buildFakePurchaseResultOnResultSmali("p${method.parameters.size - 1}")
        }
        patchExpandedMethod(PurchaseProductBridgeFingerprint) { method ->
            buildFakePurchaseResultOnResultSmali("p${method.parameters.size - 1}")
        }
        patchExpandedMethod(PurchaseSubscriptionOptionBridgeFingerprint) { method ->
            buildFakePurchaseResultOnResultSmali("p${method.parameters.size - 1}")
        }

        // -------------------------------------------------------------------
        // Layer 3: RNPurchasesModule direct React Native Promise resolution
        // Instance methods: p0 = `this`, so the trailing Promise parameter is p{size}.
        // -------------------------------------------------------------------
        patchExpandedMethod(RNPurchasesPurchasePackageFingerprint, logMatch = true) { method ->
            buildFakePromisePurchaseResultSmali("p${method.parameters.size}")
        }
        patchExpandedMethod(RNPurchasesPurchaseProductFingerprint, logMatch = true) { method ->
            buildFakePromisePurchaseResultSmali("p${method.parameters.size}")
        }
        patchExpandedMethod(RNPurchasesPurchaseSubscriptionOptionFingerprint, logMatch = true) { method ->
            buildFakePromisePurchaseResultSmali("p${method.parameters.size}")
        }
        patchExpandedMethod(RNPurchasesGetCustomerInfoFingerprint, logMatch = true) { method ->
            buildFakePromiseCustomerInfoSmali("p${method.parameters.size}")
        }
        patchExpandedMethod(RNPurchasesRestorePurchasesFingerprint, logMatch = true) { method ->
            buildFakePromiseCustomerInfoSmali("p${method.parameters.size}")
        }
    }
}

// ---------------------------------------------------------------------------
// Constants & Smali Payload Builders
// ---------------------------------------------------------------------------

private const val PRIMARY_ENTITLEMENT = "Swellnet Pro"
private const val PRODUCT_ID = "swellnet_pro_yearly"
private const val TX_ID = "swellnet_tx_001"
private const val PURCHASE_ISO = "2024-01-01T00:00:00Z"
private const val PURCHASE_MILLIS = "1704067200000.0"
private const val EXPIRATION_ISO = "2099-01-01T00:00:00Z"
private const val EXPIRATION_MILLIS = "4070908800000.0"

/**
 * Entitlement keys populated across `entitlements.all` and `entitlements.active` so any
 * key lookup performed by Swellnet's Hermes bundle resolves to an active Pro entitlement.
 */
private val ENTITLEMENT_ALIASES = listOf(
    "Swellnet Pro",
    "swellnet_pro",
    "swellnet_pro_yearly",
    "pro",
    "premium",
    "pro_access",
    "pro_forecasts",
    "cams",
    "surf_forecasts",
    "pro_subscription",
    "subscriber",
    "active",
    "default",
)

private val SUBSCRIPTION_ALIASES = listOf(
    "swellnet_pro_yearly",
    "swellnet_pro",
    "pro",
)

/**
 * Clones a matched method with +10 scratch local registers (`v0..v9`), replaces it in its
 * defining class, and prepends the Smali instructions returned by [smaliProvider].
 */
private fun BytecodePatchContext.patchExpandedMethod(
    fingerprint: Fingerprint,
    additionalRegisters: Int = 10,
    logMatch: Boolean = false,
    smaliProvider: (com.android.tools.smali.dexlib2.iface.Method) -> String,
) {
    val original = fingerprint.method
    if (logMatch) {
        println(
            "[Swellnet] Matched ${original.definingClass}#${original.name} " +
                "(params=${original.parameters.size})"
        )
    }
    val expanded = original.cloneMutable(additionalRegisters = additionalRegisters)
    fingerprint.classDef.methods.apply {
        remove(original)
        add(expanded)
    }
    expanded.addInstructionsWithLabels(0, smaliProvider(original))
}

/**
 * Generates Smali that mutates a `org.json.JSONObject` held in [bodyReg] in place,
 * injecting active `subscriber.entitlements`, `subscriber.subscriptions`, and
 * `active_entitlements` before RevenueCat parses it.
 */
private fun buildCustomerInfoJsonMutationSmali(bodyReg: String): String = """
    if-eqz $bodyReg, :morphe_skip

    # Ensure root "subscriber" JSONObject exists
    const-string v0, "subscriber"
    invoke-virtual {$bodyReg, v0}, Lorg/json/JSONObject;->optJSONObject(Ljava/lang/String;)Lorg/json/JSONObject;
    move-result-object v0
    if-nez v0, :morphe_has_sub_root

    new-instance v0, Lorg/json/JSONObject;
    invoke-direct {v0}, Lorg/json/JSONObject;-><init>()V
    const-string v3, "subscriber"
    invoke-virtual {$bodyReg, v3, v0}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    :morphe_has_sub_root
    const-string v3, "is_sandbox"
    const/4 v1, 0x0
    invoke-virtual {v0, v3, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Z)Lorg/json/JSONObject;

    # Ensure subscriber.entitlements exists and populate active entitlement aliases
    const-string v3, "entitlements"
    invoke-virtual {v0, v3}, Lorg/json/JSONObject;->optJSONObject(Ljava/lang/String;)Lorg/json/JSONObject;
    move-result-object v3
    if-nez v3, :morphe_has_ent

    new-instance v3, Lorg/json/JSONObject;
    invoke-direct {v3}, Lorg/json/JSONObject;-><init>()V
    const-string v4, "entitlements"
    invoke-virtual {v0, v4, v3}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    :morphe_has_ent
    new-instance v4, Lorg/json/JSONObject;
    invoke-direct {v4}, Lorg/json/JSONObject;-><init>()V

    const-string v5, "expires_date"
    const-string v1, "$EXPIRATION_ISO"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "product_identifier"
    const-string v1, "$PRODUCT_ID"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "purchase_date"
    const-string v1, "$PURCHASE_ISO"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "$PRIMARY_ENTITLEMENT"
    invoke-virtual {v3, v5, v4}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "swellnet_pro"
    invoke-virtual {v3, v5, v4}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "pro"
    invoke-virtual {v3, v5, v4}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "premium"
    invoke-virtual {v3, v5, v4}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    # Ensure subscriber.subscriptions exists and populate swellnet_pro_yearly entry
    const-string v3, "subscriptions"
    invoke-virtual {v0, v3}, Lorg/json/JSONObject;->optJSONObject(Ljava/lang/String;)Lorg/json/JSONObject;
    move-result-object v3
    if-nez v3, :morphe_has_sub

    new-instance v3, Lorg/json/JSONObject;
    invoke-direct {v3}, Lorg/json/JSONObject;-><init>()V
    const-string v4, "subscriptions"
    invoke-virtual {v0, v4, v3}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    :morphe_has_sub
    new-instance v4, Lorg/json/JSONObject;
    invoke-direct {v4}, Lorg/json/JSONObject;-><init>()V

    const-string v5, "expires_date"
    const-string v1, "$EXPIRATION_ISO"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "purchase_date"
    const-string v1, "$PURCHASE_ISO"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "original_purchase_date"
    const-string v1, "$PURCHASE_ISO"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "store"
    const-string v1, "play_store"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "ownership_type"
    const-string v1, "PURCHASED"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "period_type"
    const-string v1, "normal"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "store_transaction_id"
    const-string v1, "$TX_ID"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "product_plan_identifier"
    const-string v1, "$PRODUCT_ID"
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    const-string v5, "is_sandbox"
    const/4 v1, 0x0
    invoke-virtual {v4, v5, v1}, Lorg/json/JSONObject;->put(Ljava/lang/String;Z)Lorg/json/JSONObject;

    const-string v5, "$PRODUCT_ID"
    invoke-virtual {v3, v5, v4}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    # Ensure root active_entitlements JSONArray contains "Swellnet Pro" and "pro"
    const-string v3, "active_entitlements"
    invoke-virtual {$bodyReg, v3}, Lorg/json/JSONObject;->optJSONArray(Ljava/lang/String;)Lorg/json/JSONArray;
    move-result-object v3
    if-nez v3, :morphe_has_active

    new-instance v3, Lorg/json/JSONArray;
    invoke-direct {v3}, Lorg/json/JSONArray;-><init>()V
    const-string v4, "active_entitlements"
    invoke-virtual {$bodyReg, v4, v3}, Lorg/json/JSONObject;->put(Ljava/lang/String;Ljava/lang/Object;)Lorg/json/JSONObject;

    :morphe_has_active
    const-string v4, "$PRIMARY_ENTITLEMENT"
    invoke-virtual {v3, v4}, Lorg/json/JSONArray;->put(Ljava/lang/Object;)Lorg/json/JSONArray;

    const-string v4, "pro"
    invoke-virtual {v3, v4}, Lorg/json/JSONArray;->put(Ljava/lang/Object;)Lorg/json/JSONArray;

    :morphe_skip
    nop
""".trimIndent()

/**
 * Generates shared Smali constructing a full RevenueCat `CustomerInfo` `HashMap` in register `v5`.
 * Uses local registers `v0..v6` (requires >= 7 local registers).
 */
private fun buildCustomerInfoMapInV5Smali(): String {
    val entPuts = ENTITLEMENT_ALIASES.joinToString("\n\n") { key ->
        """
        const-string v0, "$key"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
        """.trimIndent()
    }

    val subAdds = SUBSCRIPTION_ALIASES.joinToString("\n\n") { key ->
        """
        const-string v0, "$key"
        invoke-virtual {v4, v0}, Ljava/util/ArrayList;->add(Ljava/lang/Object;)Z
        """.trimIndent()
    }

    val subMapPuts = SUBSCRIPTION_ALIASES.joinToString("\n\n") { key ->
        """
        const-string v0, "$key"
        invoke-virtual {v6, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
        """.trimIndent()
    }

    return """
        # 1. Single EntitlementInfo map (v1)
        new-instance v1, Ljava/util/HashMap;
        invoke-direct {v1}, Ljava/util/HashMap;-><init>()V

        const-string v0, "identifier"
        const-string v2, "$PRIMARY_ENTITLEMENT"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "isActive"
        sget-object v2, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "willRenew"
        sget-object v2, Ljava/lang/Boolean;->TRUE:Ljava/lang/Boolean;
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "periodType"
        const-string v2, "NORMAL"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "latestPurchaseDate"
        const-string v2, "$PURCHASE_ISO"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "latestPurchaseDateMillis"
        const-wide v2, $PURCHASE_MILLIS
        invoke-static {v2, v3}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v2
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "originalPurchaseDate"
        const-string v2, "$PURCHASE_ISO"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "originalPurchaseDateMillis"
        const-wide v2, $PURCHASE_MILLIS
        invoke-static {v2, v3}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v2
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "expirationDate"
        const-string v2, "$EXPIRATION_ISO"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "expirationDateMillis"
        const-wide v2, $EXPIRATION_MILLIS
        invoke-static {v2, v3}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v2
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "store"
        const-string v2, "PLAY_STORE"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "productIdentifier"
        const-string v2, "$PRODUCT_ID"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "productPlanIdentifier"
        const-string v2, "$PRODUCT_ID"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "isSandbox"
        sget-object v2, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "ownershipType"
        const-string v2, "PURCHASED"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "verification"
        const-string v2, "VERIFIED"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        # 2. Entitlements lookup map (v2) populated with all common alias keys
        new-instance v2, Ljava/util/HashMap;
        invoke-direct {v2}, Ljava/util/HashMap;-><init>()V

        $entPuts

        # 3. EntitlementInfos wrapper (v3) with both "all" and "active"
        new-instance v3, Ljava/util/HashMap;
        invoke-direct {v3}, Ljava/util/HashMap;-><init>()V

        const-string v0, "all"
        invoke-virtual {v3, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "active"
        invoke-virtual {v3, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "verification"
        const-string v2, "VERIFIED"
        invoke-virtual {v3, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        # 4. Active subscription identifier list (v4)
        new-instance v4, Ljava/util/ArrayList;
        invoke-direct {v4}, Ljava/util/ArrayList;-><init>()V

        $subAdds

        # 5. SubscriptionInfo detail map (v2)
        new-instance v2, Ljava/util/HashMap;
        invoke-direct {v2}, Ljava/util/HashMap;-><init>()V

        const-string v0, "productIdentifier"
        const-string v1, "$PRODUCT_ID"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "purchaseDate"
        const-string v1, "$PURCHASE_ISO"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "purchaseDateMillis"
        const-wide v1, $PURCHASE_MILLIS
        invoke-static {v1, v2}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v1
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "originalPurchaseDate"
        const-string v1, "$PURCHASE_ISO"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "originalPurchaseDateMillis"
        const-wide v1, $PURCHASE_MILLIS
        invoke-static {v1, v2}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v1
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "expirationDate"
        const-string v1, "$EXPIRATION_ISO"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "expirationDateMillis"
        const-wide v1, $EXPIRATION_MILLIS
        invoke-static {v1, v2}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v1
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "store"
        const-string v1, "PLAY_STORE"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "isSandbox"
        sget-object v1, Ljava/lang/Boolean;->FALSE:Ljava/lang/Boolean;
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "ownershipType"
        const-string v1, "PURCHASED"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "periodType"
        const-string v1, "NORMAL"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "storeTransactionId"
        const-string v1, "$TX_ID"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        # 6. subscriptionsByProductIdentifier map (v6)
        new-instance v6, Ljava/util/HashMap;
        invoke-direct {v6}, Ljava/util/HashMap;-><init>()V

        $subMapPuts

        # 7. Root CustomerInfo map (v5)
        new-instance v5, Ljava/util/HashMap;
        invoke-direct {v5}, Ljava/util/HashMap;-><init>()V

        const-string v0, "entitlements"
        invoke-virtual {v5, v0, v3}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "activeSubscriptions"
        invoke-virtual {v5, v0, v4}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "allPurchasedProductIdentifiers"
        invoke-virtual {v5, v0, v4}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "subscriptionsByProductIdentifier"
        invoke-virtual {v5, v0, v6}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "latestExpirationDate"
        const-string v1, "$EXPIRATION_ISO"
        invoke-virtual {v5, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "latestExpirationDateMillis"
        const-wide v1, $EXPIRATION_MILLIS
        invoke-static {v1, v2}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v1
        invoke-virtual {v5, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "firstSeen"
        const-string v1, "$PURCHASE_ISO"
        invoke-virtual {v5, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "firstSeenMillis"
        const-wide v1, $PURCHASE_MILLIS
        invoke-static {v1, v2}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v1
        invoke-virtual {v5, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "originalAppUserId"
        const-string v1, "swellnet_user"
        invoke-virtual {v5, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "requestDate"
        const-string v1, "$PURCHASE_ISO"
        invoke-virtual {v5, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "requestDateMillis"
        const-wide v1, $PURCHASE_MILLIS
        invoke-static {v1, v2}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v1
        invoke-virtual {v5, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "managementURL"
        const-string v1, "https://swellnet.com"
        invoke-virtual {v5, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
    """.trimIndent()
}

/**
 * Wraps the `CustomerInfo` map in `v5` with `transaction` (`v7`) and a combined purchase result
 * map (`v8`) containing `customerInfo`, `productIdentifier`, `transaction`, plus flattened top-level
 * fields from `v5`.
 */
private fun buildPurchaseResultMapInV8Smali(): String = """
    ${buildCustomerInfoMapInV5Smali()}

    # 8. StoreTransaction map (v7)
    new-instance v7, Ljava/util/HashMap;
    invoke-direct {v7}, Ljava/util/HashMap;-><init>()V

    const-string v0, "transactionIdentifier"
    const-string v1, "$TX_ID"
    invoke-virtual {v7, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

    const-string v0, "productIdentifier"
    const-string v1, "$PRODUCT_ID"
    invoke-virtual {v7, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

    const-string v0, "purchaseDate"
    const-string v1, "$PURCHASE_ISO"
    invoke-virtual {v7, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

    # 9. PurchaseResult map (v8)
    new-instance v8, Ljava/util/HashMap;
    invoke-direct {v8}, Ljava/util/HashMap;-><init>()V

    const-string v0, "customerInfo"
    invoke-virtual {v8, v0, v5}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

    const-string v0, "productIdentifier"
    const-string v1, "$PRODUCT_ID"
    invoke-virtual {v8, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

    const-string v0, "transaction"
    invoke-virtual {v8, v0, v7}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

    invoke-virtual {v8, v5}, Ljava/util/HashMap;->putAll(Ljava/util/Map;)V
""".trimIndent()

private fun buildFakeCustomerInfoOnResultSmali(onResultReg: String): String = """
    ${buildCustomerInfoMapInV5Smali()}

    move-object/from16 v0, $onResultReg
    invoke-interface {v0, v5}, Lcom/revenuecat/purchases/hybridcommon/OnResult;->onReceived(Ljava/util/Map;)V
    return-void
""".trimIndent()

private fun buildFakePromiseCustomerInfoSmali(promiseReg: String): String = """
    ${buildCustomerInfoMapInV5Smali()}

    # Convert HashMap -> React Native WritableNativeMap and resolve Promise directly
    invoke-static {v5}, Lcom/facebook/react/bridge/Arguments;->makeNativeMap(Ljava/util/Map;)Lcom/facebook/react/bridge/WritableNativeMap;
    move-result-object v0

    move-object/from16 v1, $promiseReg
    invoke-interface {v1, v0}, Lcom/facebook/react/bridge/Promise;->resolve(Ljava/lang/Object;)V
    return-void
""".trimIndent()

private fun buildFakePurchaseResultOnResultSmali(onResultReg: String): String = """
    ${buildPurchaseResultMapInV8Smali()}

    move-object/from16 v0, $onResultReg
    invoke-interface {v0, v5}, Lcom/revenuecat/purchases/hybridcommon/OnResult;->onReceived(Ljava/util/Map;)V
    return-void
""".trimIndent()

private fun buildFakePromisePurchaseResultSmali(promiseReg: String): String = """
    ${buildPurchaseResultMapInV8Smali()}

    # Convert PurchaseResult HashMap -> React Native WritableNativeMap and resolve Promise directly
    invoke-static {v8}, Lcom/facebook/react/bridge/Arguments;->makeNativeMap(Ljava/util/Map;)Lcom/facebook/react/bridge/WritableNativeMap;
    move-result-object v0

    move-object/from16 v1, $promiseReg
    invoke-interface {v1, v0}, Lcom/facebook/react/bridge/Promise;->resolve(Ljava/lang/Object;)V
    return-void
""".trimIndent()

private fun buildOfferingMapInV4Smali(includePriceFields: Boolean): String {
    val priceFields = if (includePriceFields) {
        """
        const-string v0, "price"
        const-wide/16 v2, 0x0
        invoke-static {v2, v3}, Ljava/lang/Double;->valueOf(D)Ljava/lang/Double;
        move-result-object v2
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "priceString"
        const-string v2, "$0.00"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "currencyCode"
        const-string v2, "AUD"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "productCategory"
        const-string v2, "SUBSCRIPTION"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "productType"
        const-string v2, "AUTO_RENEWABLE_SUBSCRIPTION"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
        """.trimIndent()
    } else {
        ""
    }

    return """
        # 1. Empty discounts & subscriptionOptions lists (v6, v7)
        new-instance v6, Ljava/util/ArrayList;
        invoke-direct {v6}, Ljava/util/ArrayList;-><init>()V

        new-instance v7, Ljava/util/ArrayList;
        invoke-direct {v7}, Ljava/util/ArrayList;-><init>()V

        # 2. StoreProduct map (v1)
        new-instance v1, Ljava/util/HashMap;
        invoke-direct {v1}, Ljava/util/HashMap;-><init>()V

        const-string v0, "identifier"
        const-string v2, "$PRODUCT_ID"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "description"
        const-string v2, "Swellnet Pro Yearly Subscription"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "title"
        const-string v2, "$PRIMARY_ENTITLEMENT"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        $priceFields

        const-string v0, "subscriptionPeriod"
        const-string v2, "P1Y"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "discounts"
        invoke-virtual {v1, v0, v6}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "subscriptionOptions"
        invoke-virtual {v1, v0, v7}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "presentedOfferingIdentifier"
        const-string v2, "default"
        invoke-virtual {v1, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        # 3. presentedOfferingContext map (v8)
        new-instance v8, Ljava/util/HashMap;
        invoke-direct {v8}, Ljava/util/HashMap;-><init>()V

        const-string v0, "offeringIdentifier"
        const-string v2, "default"
        invoke-virtual {v8, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        # 4. Package map (v2)
        new-instance v2, Ljava/util/HashMap;
        invoke-direct {v2}, Ljava/util/HashMap;-><init>()V

        const-string v0, "identifier"
        const-string v3, "${'$'}rc_annual"
        invoke-virtual {v2, v0, v3}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "packageType"
        const-string v3, "ANNUAL"
        invoke-virtual {v2, v0, v3}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "product"
        invoke-virtual {v2, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "offeringIdentifier"
        const-string v3, "default"
        invoke-virtual {v2, v0, v3}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "presentedOfferingContext"
        invoke-virtual {v2, v0, v8}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        # 5. availablePackages list (v3)
        new-instance v3, Ljava/util/ArrayList;
        invoke-direct {v3}, Ljava/util/ArrayList;-><init>()V
        invoke-virtual {v3, v2}, Ljava/util/ArrayList;->add(Ljava/lang/Object;)Z

        # 6. Empty metadata map (v8)
        new-instance v8, Ljava/util/HashMap;
        invoke-direct {v8}, Ljava/util/HashMap;-><init>()V

        # 7. Offering map (v4)
        new-instance v4, Ljava/util/HashMap;
        invoke-direct {v4}, Ljava/util/HashMap;-><init>()V

        const-string v0, "identifier"
        const-string v1, "default"
        invoke-virtual {v4, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "serverDescription"
        const-string v1, "$PRIMARY_ENTITLEMENT"
        invoke-virtual {v4, v0, v1}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "availablePackages"
        invoke-virtual {v4, v0, v3}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "annual"
        invoke-virtual {v4, v0, v2}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

        const-string v0, "metadata"
        invoke-virtual {v4, v0, v8}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;
    """.trimIndent()
}

private fun buildFakeOfferingsOnResultSmali(onResultReg: String): String = """
    ${buildOfferingMapInV4Smali(includePriceFields = true)}

    # 8. allOfferingsMap (v3)
    new-instance v3, Ljava/util/HashMap;
    invoke-direct {v3}, Ljava/util/HashMap;-><init>()V

    const-string v0, "default"
    invoke-virtual {v3, v0, v4}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

    # 9. Root Offerings map (v5)
    new-instance v5, Ljava/util/HashMap;
    invoke-direct {v5}, Ljava/util/HashMap;-><init>()V

    const-string v0, "all"
    invoke-virtual {v5, v0, v3}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

    const-string v0, "current"
    invoke-virtual {v5, v0, v4}, Ljava/util/HashMap;->put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;

    move-object/from16 v0, $onResultReg
    invoke-interface {v0, v5}, Lcom/revenuecat/purchases/hybridcommon/OnResult;->onReceived(Ljava/util/Map;)V
    return-void
""".trimIndent()

private fun buildFakeCurrentOfferingForPlacementSmali(onNullableResultReg: String): String = """
    ${buildOfferingMapInV4Smali(includePriceFields = false)}

    move-object/from16 v0, $onNullableResultReg
    invoke-interface {v0, v4}, Lcom/revenuecat/purchases/hybridcommon/OnNullableResult;->onReceived(Ljava/lang/Object;)V
    return-void
""".trimIndent()
