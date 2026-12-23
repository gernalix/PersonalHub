package com.gernalix.personalhub.bridge

import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in fixture enrollment for the CLI/ADB acceptance test, in the disposable QA package. */
@RunWith(AndroidJUnit4::class)
class DataBridgeTransportSetup {
    @Test
    fun configureFixture() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val mode = args.getString("bridge_fixture_mode")
        assumeNotNull(mode)
        val context = ApplicationProvider.getApplicationContext<Context>()
        check(context.packageName == "com.gernalix.personalhub.qa10412" && Build.DEVICE == "akita")
        when (mode) {
            "read", "write" -> {
                val key = requireNotNull(args.getString("bridge_public_key"))
                BridgeAuthorization.revoke(context)
                BridgeAuthorization.authorize(context, key, write = mode == "write")
            }
            "revoke" -> BridgeAuthorization.revoke(context)
            else -> error("Invalid bridge fixture mode")
        }
        Unit
    }
}
