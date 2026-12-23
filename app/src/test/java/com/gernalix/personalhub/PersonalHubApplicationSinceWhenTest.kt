package com.gernalix.personalhub

import android.os.Looper
import com.gernalix.personalhub.core.database.DatabaseStartupGate
import com.gernalix.personalhub.core.database.DatabaseVault
import com.gernalix.personalhub.core.hubcontext.HubContextRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.experimental.LazyApplication
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@LazyApplication(LazyApplication.LazyLoad.ON)
@Config(sdk = [36], application = PersonalHubApplication::class)
class PersonalHubApplicationSinceWhenTest {
    private fun directorySync(sync: ((File) -> Unit)?) {
        DatabaseVault::class.java.getDeclaredMethod(
            "setDirectorySyncForTests\$database", Function1::class.java,
        ).invoke(DatabaseVault, sync)
    }

    @After fun resetDirectorySync() = directorySync(null)

    @Test fun databaseStartupRegistersAllSinceWhenProvenanceProviders() {
        // Robolectric's Os.open returns EIO for a directory. Install the host
        // equivalent before onCreate starts the real asynchronous database gate.
        val synced = AtomicBoolean()
        directorySync { directory ->
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
            synced.set(true)
        }
        RuntimeEnvironment.getApplication()

        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (runCatching { HubContextRuntime.adapters().isEmpty() }.getOrDefault(true) &&
            !DatabaseStartupGate.requiresDatabaseRecovery() && System.nanoTime() < deadline
        ) {
            main.idle()
            Thread.sleep(10)
        }

        assertFalse("Application startup blocked", DatabaseStartupGate.requiresDatabaseRecovery())
        assertTrue("First database publication did not sync its directory", synced.get())
        assertEquals("quick_event_entry", HubContextRuntime.adapter("timer", "quick_event_entry").entityKind)
        assertEquals("session", HubContextRuntime.adapter("timer", "session").entityKind)
        assertEquals("transaction", HubContextRuntime.adapter("soldi", "transaction").entityKind)
        assertEquals("place", HubContextRuntime.adapter("places", "place").entityKind)
        assertEquals("substance", HubContextRuntime.adapter("substances", "substance").entityKind)
        assertEquals("tag", HubContextRuntime.adapter("tags", "tag").entityKind)
        assertEquals("counter", HubContextRuntime.adapter("since_when", "counter").entityKind)
    }
}
