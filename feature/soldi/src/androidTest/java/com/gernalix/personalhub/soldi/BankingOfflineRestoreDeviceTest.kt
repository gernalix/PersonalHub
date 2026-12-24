package com.gernalix.personalhub.soldi

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.gernalix.personalhub.core.database.DatabaseGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.time.Instant

class BankingOfflineRestoreDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<BankingRenderTestActivity>()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = BankingSecureStore(context)
    private var owned = false

    @Before fun reset() {
        check(context.packageName == "com.gernalix.personalhub.soldi.test")
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk") || android.os.Build.HARDWARE.contains("ranchu"))
        owned = true
        DatabaseGate.resume()
        store.disconnect()
    }

    @After fun cleanup() { if (owned) { DatabaseGate.resume(); store.disconnect() } }

    @Test fun restoredDataIsVisibleWithoutCredentialsAndRefreshRequiresConnection() {
        val account = BankingAccount("0123456789abcdef01234567", "Revolut", listOf("EUR"), listOf("ITBD"))
        store.saveCache(BankingSnapshot(
            accounts = listOf(account),
            balances = listOf(BankingBalance(account.id, account.bank, "ITBD", BigDecimal("100"), "EUR", null, null)),
            transactions = emptyList(),
            cache = BankingCacheInfo(Instant.now(), 0, false, true, null, null),
        ))
        val backup = DatabaseVault.backupCurrent(context)
        try {
            store.disconnect()
            assertNull(store.readCache())
            DatabaseVault.importDatabaseFile(context, backup)
            // Production restarts after replacement; the isolated fixture reopens that boundary.
            PersonalHubDatabase.resetForTests()
            DatabaseGate.resume()
            assertNotNull(store.readCache())
            assertFalse(store.configuration().configured)
            compose.setContent { SoldiTheme { BankingScreen() } }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithText(accountLabel("Revolut", "EUR")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onAllNodesWithText(accountLabel("Revolut", "EUR"))[0].assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.banking_offline_cache)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.banking_refresh)).assertIsNotEnabled()
            compose.onNodeWithText(context.getString(R.string.banking_token)).assertDoesNotExist()
            val screenshot = File(requireNotNull(compose.activity.getExternalFilesDir(null)), "banking-offline-cache.png")
            screenshot.outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            assertTrue(screenshot.length() > 0)
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().addResults(
                android.os.Bundle().apply { putString("qa_screenshot", screenshot.absolutePath) })
            compose.onNodeWithText(context.getString(R.string.banking_settings)).performClick()
            compose.onNodeWithText(context.getString(R.string.banking_token)).assertIsDisplayed()
        } finally { backup.delete() }

    }
}
