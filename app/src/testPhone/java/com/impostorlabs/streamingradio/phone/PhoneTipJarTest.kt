package com.impostorlabs.streamingradio.phone

import android.app.Activity
import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.media3.common.util.UnstableApi
import com.impostorlabs.streamingradio.R
import com.impostorlabs.streamingradio.playback.StreamingRadioService
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28], application = Application::class)
class PhoneTipJarTest {

    @Before
    fun preventServiceBind() {
        val app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).declareComponentUnbindable(
            android.content.ComponentName(app, StreamingRadioService::class.java)
        )
    }

    @After
    fun resetGateway() {
        PhoneTipJarFactory.overrideGateway = null
    }

    @Test
    fun tipJarDialogDisplaysAllTiersIncludingOpenTierAndHandlesPurchase() {
        val launched = mutableListOf<TipJarTier>()
        var closed = false
        PhoneTipJarFactory.overrideGateway = {
            object : TipJarGateway {
                override fun loadCatalog(onState: (TipJarState) -> Unit) {
                    onState(
                        TipJarState.Ready(
                            mapOf(
                                TipJarTier.SMALL to "$1.99",
                                TipJarTier.MEDIUM to "$4.99",
                                TipJarTier.LARGE to "$9.99",
                                TipJarTier.CUSTOM to "$1.00"
                            )
                        )
                    )
                }

                override fun launchTip(
                    activity: Activity,
                    tier: TipJarTier,
                    onOutcome: (TipJarPurchaseOutcome) -> Unit
                ) {
                    launched += tier
                    onOutcome(TipJarPurchaseOutcome.THANKS)
                }

                override fun close() {
                    closed = true
                }
            }
        }

        val host = Robolectric.buildActivity(PhoneSettingsActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = host.setup().get()
            val content = activity.findViewById<View>(android.R.id.content)
            val tipRow = content.findViewWithTag<View>("phone_settings_tip_jar_row")
            assertNotNull("Phone Settings must expose Support Streaming Radio row", tipRow)
            assertTrue(tipRow.performClick())

            val dialog = ShadowDialog.getLatestDialog()
            assertNotNull("Tip jar dialog should open", dialog)
            val dialogRoot = dialog.window!!.decorView

            val customRow = dialogRoot.findViewWithTag<View>("tip_jar_tier_tip_custom_unit")
            assertNotNull("Open multi-quantity tier must be shown", customRow)
            assertTrue(customRow.isEnabled)

            val customTexts = descendants(customRow).filterIsInstance<TextView>().map { it.text.toString() }
            assertTrue("Expected formatted multi-quantity price in $customTexts", customTexts.any { it == "$1.00 × qty" })

            assertTrue(customRow.performClick())
            assertEquals(listOf(TipJarTier.CUSTOM), launched)

            val status = dialogRoot.findViewWithTag<TextView>("tip_jar_status")
            assertEquals("Thank you for supporting Streaming Radio.", status.text.toString())
        } finally {
            host.pause().stop().destroy()
        }
        assertTrue("TipJarGateway should close on Activity destroy", closed)
    }

    @Test
    fun tipJarDialogDisablesRowsWhenBillingUnavailable() {
        PhoneTipJarFactory.overrideGateway = {
            object : TipJarGateway {
                override fun loadCatalog(onState: (TipJarState) -> Unit) {
                    onState(TipJarState.Unavailable)
                }

                override fun launchTip(
                    activity: Activity,
                    tier: TipJarTier,
                    onOutcome: (TipJarPurchaseOutcome) -> Unit
                ) = Unit

                override fun close() = Unit
            }
        }

        val host = Robolectric.buildActivity(PhoneSettingsActivity::class.java)
        host.get().setTheme(R.style.Theme_StreamingRadioPhone)
        try {
            val activity = host.setup().get()
            val tipRow = activity.findViewById<View>(android.R.id.content)
                .findViewWithTag<View>("phone_settings_tip_jar_row")
            assertTrue(tipRow.performClick())

            val dialogRoot = ShadowDialog.getLatestDialog().window!!.decorView
            for (tier in TipJarTier.entries) {
                val row = dialogRoot.findViewWithTag<View>("tip_jar_tier_${tier.productId}")
                assertFalse("Tier ${tier.productId} must stay disabled when unavailable", row.isEnabled)
            }
            val status = dialogRoot.findViewWithTag<TextView>("tip_jar_status")
            assertEquals(
                "Google Play Billing is unavailable on this device right now.",
                status.text.toString()
            )
        } finally {
            host.pause().stop().destroy()
        }
    }

    @Test
    fun selectTipOfferPrefersPurchaseOptionsListWithOfferTokenAndFallsBackToLegacy() {
        val preferred = selectTipOffer(
            offersFromList = listOf(
                ResolvedTipOffer(formattedPrice = "$1.00", offerToken = "  "),
                ResolvedTipOffer(formattedPrice = "$1.00", offerToken = "offer-token-custom-1")
            ),
            legacyOffer = ResolvedTipOffer(formattedPrice = "$1.00", offerToken = null)
        )
        assertEquals(
            ResolvedTipOffer(formattedPrice = "$1.00", offerToken = "offer-token-custom-1"),
            preferred
        )

        val fallback = selectTipOffer(
            offersFromList = emptyList(),
            legacyOffer = ResolvedTipOffer(formattedPrice = "$4.99", offerToken = "legacy-token")
        )
        assertEquals(
            ResolvedTipOffer(formattedPrice = "$4.99", offerToken = "legacy-token"),
            fallback
        )

        val tokenless = selectTipOffer(
            offersFromList = listOf(ResolvedTipOffer(formattedPrice = "$1.99", offerToken = null)),
            legacyOffer = null
        )
        assertEquals(
            ResolvedTipOffer(formattedPrice = "$1.99", offerToken = null),
            tokenless
        )
    }

    private fun descendants(root: View): List<View> {
        val result = mutableListOf(root)
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                result += descendants(root.getChildAt(index))
            }
        }
        return result
    }
}
