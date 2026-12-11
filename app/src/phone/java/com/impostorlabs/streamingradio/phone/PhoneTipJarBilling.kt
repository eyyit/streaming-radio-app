package com.impostorlabs.streamingradio.phone

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams

internal enum class TipJarTier(
    val productId: String,
    val isMultiQuantity: Boolean = false
) {
    SMALL("tip_small"),
    MEDIUM("tip_medium"),
    LARGE("tip_large"),
    CUSTOM("tip_custom_unit", isMultiQuantity = true);

    companion object {
        val ALL_PRODUCT_IDS: List<String> = entries.map { it.productId }
    }
}

internal sealed class TipJarState {
    data object Loading : TipJarState()
    data class Ready(val formattedPrices: Map<TipJarTier, String>) : TipJarState()
    data object Unavailable : TipJarState()
}

internal enum class TipJarPurchaseOutcome {
    THANKS,
    PENDING,
    CANCELLED,
    ERROR
}

internal interface TipJarGateway {
    fun loadCatalog(onState: (TipJarState) -> Unit)
    fun launchTip(activity: Activity, tier: TipJarTier, onOutcome: (TipJarPurchaseOutcome) -> Unit)
    fun close()
}

internal object PhoneTipJarFactory {
    @Volatile
    var overrideGateway: ((Context) -> TipJarGateway)? = null

    fun create(context: Context): TipJarGateway =
        overrideGateway?.invoke(context) ?: PlayTipJarGateway(context.applicationContext)
}

internal data class ResolvedTipOffer(
    val formattedPrice: String,
    val offerToken: String?
)

internal fun selectTipOffer(
    offersFromList: List<ResolvedTipOffer>,
    legacyOffer: ResolvedTipOffer?
): ResolvedTipOffer? {
    val normalizedList = offersFromList.mapNotNull { offer ->
        val price = offer.formattedPrice.trim()
        if (price.isEmpty()) {
            null
        } else {
            val token = offer.offerToken?.trim()?.takeIf { it.isNotEmpty() }
            ResolvedTipOffer(formattedPrice = price, offerToken = token)
        }
    }
    val preferred = normalizedList.firstOrNull { it.offerToken != null }
        ?: normalizedList.firstOrNull()
    if (preferred != null) return preferred
    val legacy = legacyOffer ?: return null
    val legacyPrice = legacy.formattedPrice.trim()
    if (legacyPrice.isEmpty()) return null
    return ResolvedTipOffer(
        formattedPrice = legacyPrice,
        offerToken = legacy.offerToken?.trim()?.takeIf { it.isNotEmpty() }
    )
}

internal class PlayTipJarGateway(
    context: Context
) : TipJarGateway, PurchasesUpdatedListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val productDetailsByTier = mutableMapOf<TipJarTier, Pair<ProductDetails, String?>>()
    private var pendingOutcome: ((TipJarPurchaseOutcome) -> Unit)? = null
    private var closed = false

    private val billingClient: BillingClient = BillingClient.newBuilder(context)
        .setListener(this)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .build()
        )
        .enableAutoServiceReconnection()
        .build()

    override fun loadCatalog(onState: (TipJarState) -> Unit) {
        if (closed) return
        postMain { onState(TipJarState.Loading) }
        if (billingClient.isReady) {
            queryProductsAndDrainUnconsumed(onState)
            return
        }
        runCatching {
            billingClient.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(billingResult: BillingResult) {
                    if (closed) return
                    if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                        queryProductsAndDrainUnconsumed(onState)
                    } else {
                        postMain { onState(TipJarState.Unavailable) }
                    }
                }

                override fun onBillingServiceDisconnected() {
                    // Auto-reconnection handles subsequent requests when Play Services returns.
                }
            })
        }.onFailure {
            postMain { onState(TipJarState.Unavailable) }
        }
    }

    private fun queryProductsAndDrainUnconsumed(onState: (TipJarState) -> Unit) {
        drainUnconsumedPurchases()
        val products = TipJarTier.entries.map { tier ->
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(tier.productId)
                .setProductType(BillingClient.ProductType.INAPP)
                .build()
        }
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(products)
            .build()
        billingClient.queryProductDetailsAsync(params) { billingResult, queryResult ->
            if (closed) return@queryProductDetailsAsync
            if (billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
                postMain { onState(TipJarState.Unavailable) }
                return@queryProductDetailsAsync
            }
            val detailsList = queryResult.productDetailsList
            val prices = mutableMapOf<TipJarTier, String>()
            productDetailsByTier.clear()
            for (details in detailsList) {
                val tier = TipJarTier.entries.firstOrNull { it.productId == details.productId }
                    ?: continue
                val offerList = details.oneTimePurchaseOfferDetailsList.orEmpty().map { offer ->
                    val token: String? = offer.offerToken
                    ResolvedTipOffer(
                        formattedPrice = offer.formattedPrice,
                        offerToken = token
                    )
                }
                val legacyOffer = details.oneTimePurchaseOfferDetails?.let { offer ->
                    val token: String? = offer.offerToken
                    ResolvedTipOffer(
                        formattedPrice = offer.formattedPrice,
                        offerToken = token
                    )
                }
                val resolved = selectTipOffer(offerList, legacyOffer) ?: continue
                productDetailsByTier[tier] = details to resolved.offerToken
                prices[tier] = resolved.formattedPrice
            }
            postMain {
                if (prices.isEmpty()) {
                    onState(TipJarState.Unavailable)
                } else {
                    onState(TipJarState.Ready(prices))
                }
            }
        }
    }

    override fun launchTip(
        activity: Activity,
        tier: TipJarTier,
        onOutcome: (TipJarPurchaseOutcome) -> Unit
    ) {
        if (closed) return
        val entry = productDetailsByTier[tier]
        if (entry == null || !billingClient.isReady) {
            postMain { onOutcome(TipJarPurchaseOutcome.ERROR) }
            return
        }
        val (details, offerToken) = entry
        pendingOutcome = onOutcome
        val productParamsBuilder = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
        if (!offerToken.isNullOrBlank()) {
            productParamsBuilder.setOfferToken(offerToken)
        }
        val productParams = productParamsBuilder.build()
        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .build()
        val result = runCatching { billingClient.launchBillingFlow(activity, flowParams) }.getOrNull()
        if (result == null || result.responseCode != BillingClient.BillingResponseCode.OK) {
            pendingOutcome = null
            postMain { onOutcome(TipJarPurchaseOutcome.ERROR) }
        }
    }

    override fun onPurchasesUpdated(
        billingResult: BillingResult,
        purchases: MutableList<Purchase>?
    ) {
        val callback = pendingOutcome
        when (billingResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                val items = purchases.orEmpty()
                if (items.isEmpty()) {
                    pendingOutcome = null
                    return
                }
                for (purchase in items) {
                    handlePurchase(purchase, notifyUser = true, callback = callback)
                }
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                pendingOutcome = null
                postMain { callback?.invoke(TipJarPurchaseOutcome.CANCELLED) }
            }
            else -> {
                pendingOutcome = null
                postMain { callback?.invoke(TipJarPurchaseOutcome.ERROR) }
            }
        }
    }

    private fun drainUnconsumedPurchases() {
        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.INAPP)
            .build()
        billingClient.queryPurchasesAsync(params) { result, purchases ->
            if (closed || result.responseCode != BillingClient.BillingResponseCode.OK) return@queryPurchasesAsync
            for (purchase in purchases) {
                if (purchase.products.any { it in TipJarTier.ALL_PRODUCT_IDS }) {
                    handlePurchase(purchase, notifyUser = false, callback = null)
                }
            }
        }
    }

    private fun handlePurchase(
        purchase: Purchase,
        notifyUser: Boolean,
        callback: ((TipJarPurchaseOutcome) -> Unit)?
    ) {
        when (purchase.purchaseState) {
            Purchase.PurchaseState.PURCHASED -> {
                val consumeParams = ConsumeParams.newBuilder()
                    .setPurchaseToken(purchase.purchaseToken)
                    .build()
                billingClient.consumeAsync(consumeParams) { consumeResult, _ ->
                    if (notifyUser) {
                        pendingOutcome = null
                        val outcome = if (consumeResult.responseCode == BillingClient.BillingResponseCode.OK) {
                            TipJarPurchaseOutcome.THANKS
                        } else {
                            TipJarPurchaseOutcome.ERROR
                        }
                        postMain { callback?.invoke(outcome) }
                    }
                }
            }
            Purchase.PurchaseState.PENDING -> {
                if (notifyUser) {
                    pendingOutcome = null
                    postMain { callback?.invoke(TipJarPurchaseOutcome.PENDING) }
                }
            }
            else -> Unit
        }
    }

    override fun close() {
        closed = true
        pendingOutcome = null
        runCatching { billingClient.endConnection() }
    }

    private fun postMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}
