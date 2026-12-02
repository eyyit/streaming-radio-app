package com.impostorlabs.streamingradio.transfer

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.impostorlabs.streamingradio.BuildConfig
import java.net.URI
import java.security.SecureRandom
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class PairingQrTest {
    @Test fun displayedQrRoundTripsFullPairingCapabilityWithoutRemoteQrService() = runBlocking {
        val session = createSession()
        val side = 560
        val matrix = QRCodeWriter().encode(session.pairingUrl, BarcodeFormat.QR_CODE, side, side)
        val pixels = IntArray(side * side) { offset ->
            if (matrix[offset % side, offset / side]) Color.BLACK else Color.WHITE
        }
        val bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        try {
            assertPairingBitmap(bitmap, session)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun automotiveRendererBitmapRoundTripsTheClientGeneratedCapability() = runBlocking {
        assumeTrue("The displayed pairing screen belongs to the automotive flavor", BuildConfig.IS_AUTOMOTIVE)
        val session = createSession()

        // Keep this shared test compilable for phone. Invoke the real private renderer:
        // it uses only its session argument, so no Activity or management UI is needed.
        val managementClass = Class.forName(
            "com.impostorlabs.streamingradio.automotive.RadioManagement"
        )
        val management = Mockito.mock(managementClass, Mockito.CALLS_REAL_METHODS)
        val render = managementClass.getDeclaredMethod(
            "pairingBitmap", TransferSession::class.java, Continuation::class.java
        ).apply { isAccessible = true }
        val bitmap = suspendCoroutineUninterceptedOrReturn<Bitmap> { continuation ->
            render.invoke(management, session, continuation)
        }
        try {
            assertPairingBitmap(bitmap, session)
        } finally {
            bitmap.recycle()
        }
    }

    private fun assertPairingBitmap(bitmap: Bitmap, session: TransferSession) {
        assertEquals(560, bitmap.width)
        assertEquals(560, bitmap.height)
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        assertTrue(pixels.any { it == Color.BLACK })
        assertTrue(pixels.any { it == Color.WHITE })
        assertTrue(pixels.all { it == Color.BLACK || it == Color.WHITE })

        val decoded = QRCodeReader().decode(
            BinaryBitmap(
                HybridBinarizer(
                    RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
                )
            )
        )
        assertEquals(BarcodeFormat.QR_CODE, decoded.barcodeFormat)
        assertEquals(session.pairingUrl, decoded.text)

        val uri = URI(decoded.text)
        assertEquals("https", uri.scheme)
        assertEquals("radio-transfer.example", uri.host)
        assertEquals("radio-transfer.example", uri.rawAuthority)
        assertEquals(-1, uri.port)
        assertEquals("/", uri.rawPath)
        assertNull(uri.rawUserInfo)
        assertNull(uri.rawQuery)
        assertEquals("s=${session.id}&k=${session.claimSecret}", uri.rawFragment)

        val fields = uri.rawFragment.split('&')
        assertEquals(2, fields.size)
        val pairs = fields.map { field ->
            val pieces = field.split('=', limit = 2)
            assertEquals(2, pieces.size)
            pieces[0] to pieces[1]
        }
        assertEquals(listOf("s", "k"), pairs.map { it.first })
        assertTrue(pairs.all { it.second.matches(Regex("[0-9a-f]{64}")) })
        assertEquals(session.id, pairs[0].second)
        assertEquals(session.claimSecret, pairs[1].second)
        assertNotEquals(pairs[0].second, pairs[1].second)
        assertEquals(
            "https://radio-transfer.example/#s=${pairs[0].second}&k=${pairs[1].second}",
            decoded.text
        )
        assertFalse(decoded.text.contains("fixture-owner"))
        assertFalse(decoded.text.contains("fixture-id-token"))
        assertFalse(decoded.text.contains("fixture-refresh-token"))
    }

    private suspend fun createSession(): TransferSession {
        val config = TransferConfig(
            "a".repeat(39),
            "https://qr-test.firebaseio.com",
            "https://radio-transfer.example/"
        )
        val store = MemoryStore()
        var requests = 0
        val transport = object : TransferTransport {
            override suspend fun request(
                method: String,
                url: String,
                body: String?,
                contentType: String
            ): String {
                assertEquals("application/json", contentType)
                return when (++requests) {
                    1 -> {
                        assertEquals("POST", method)
                        assertEquals(
                            "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${config.apiKey}",
                            url
                        )
                        assertTrue(JSONObject(checkNotNull(body)).getBoolean("returnSecureToken"))
                        JSONObject()
                            .put("localId", "fixture-owner")
                            .put("idToken", "fixture-id-token")
                            .put("refreshToken", "fixture-refresh-token")
                            .toString()
                    }
                    2 -> {
                        val saved = store.all().single()
                        assertEquals("PUT", method)
                        assertEquals(
                            "${config.databaseUrl}/transfers/${saved.id}.json?auth=fixture-id-token",
                            url
                        )
                        val record = JSONObject(checkNotNull(body))
                        assertEquals(saved.secret, record.getString("claimSecret"))
                        assertEquals("fixture-owner", record.getString("ownerUid"))
                        assertEquals("waiting", record.getString("status"))
                        "{}"
                    }
                    else -> error("Unexpected request: QR generation must stay local")
                }
            }
        }
        val random = object : SecureRandom() {
            private var nextByte = 0
            override fun nextBytes(bytes: ByteArray) {
                bytes.indices.forEach { bytes[it] = (nextByte++).toByte() }
            }
        }
        val now = 1_000_000L
        val session = PhoneTransferClient(config, store, transport, { now }, random).createSession()
        assertEquals(2, requests)
        val saved = store.all().single()
        assertEquals(saved.id, session.id)
        assertEquals(saved.secret, session.claimSecret)
        assertTrue(session.id.matches(Regex("[0-9a-f]{64}")))
        assertTrue(session.claimSecret.matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(session.id, session.claimSecret)
        assertEquals(now + PhoneTransferClient.LIFETIME_MS, session.expiresAt)
        assertEquals(
            "https://radio-transfer.example/#s=${session.id}&k=${session.claimSecret}",
            session.pairingUrl
        )
        return session
    }

    private class MemoryStore : TransferStore {
        private val records = linkedMapOf<String, StoredTransfer>()
        override fun all(): List<StoredTransfer> = records.values.toList()
        override fun put(value: StoredTransfer) {
            records[value.id] = value
        }
        override fun remove(id: String) {
            records.remove(id)
        }
    }
}
