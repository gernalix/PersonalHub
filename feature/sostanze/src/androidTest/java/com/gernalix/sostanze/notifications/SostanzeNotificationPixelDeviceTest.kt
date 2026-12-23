package com.gernalix.sostanze.notifications

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gernalix.personalhub.core.alerts.HubNotificationPlatform
import com.gernalix.personalhub.core.database.DatabaseProfiles
import com.gernalix.personalhub.core.database.PersonalHubDatabase
import com.gernalix.sostanze.R
import com.gernalix.sostanze.data.IntakeOutcome
import com.gernalix.sostanze.data.InteractionRuleEntity
import com.gernalix.sostanze.data.InteractionTargetKinds
import com.gernalix.sostanze.data.SostanzeRepository
import com.gernalix.sostanze.data.SubstanceEntity
import com.gernalix.sostanze.data.SubstanceSaveOutcome
import com.gernalix.sostanze.data.SubstanceTypes
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SostanzeNotificationPixelDeviceTest {
    @Test fun restoredInteractionAlarmUsesCanonicalSubstanceName() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "com.gernalix.sostanze.test")
        check(Build.MANUFACTURER.equals("Google", ignoreCase = true) && Build.MODEL == "Pixel 8a")
        check(InstrumentationRegistry.getArguments().getString("physicalQaAuthorized") == "true")
        check(HubNotificationPlatform.canPost(context)) { "Grant QA package notification permission before running" }

        val db = PersonalHubDatabase.get(context)
        db.openHelper.writableDatabase
        val repository = SostanzeRepository(db)
        val suffix = UUID.randomUUID().toString().take(8)
        val targetName = "QA synthetic target $suffix"
        val source = create(repository, "QA synthetic source $suffix")
        val target = create(repository, targetName)
        repository.saveInteractionRule(
            InteractionRuleEntity(sourceSubstanceId = source, avoidAfterHours = 20.0 / 3600, avoidBeforeHours = 0.0),
            InteractionTargetKinds.SPECIFIC, target,
        )
        val now = System.currentTimeMillis()
        assertTrue(repository.recordIntake(source, now) is IntakeOutcome.Recorded)
        val plan = SostanzeNotificationPlans(db).upcoming(now, ZoneId.systemDefault())
            .single { it.kind == SostanzeNotificationPlans.INTERACTION && it.entityId == target }
        val tag = SostanzePlannedAlarm(DatabaseProfiles.activeProfileId(context), plan).uri().toString()
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        try {
            SostanzeNotificationRestoreReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))

            val deadline = SystemClock.elapsedRealtime() + 60_000
            var posted = manager.activeNotifications.firstOrNull { it.tag == tag }
            while (posted == null && SystemClock.elapsedRealtime() < deadline) {
                delay(250)
                posted = manager.activeNotifications.firstOrNull { it.tag == tag }
            }
            assertNotNull("The restored interaction alarm delivered an Android notification", posted)
            assertEquals(
                context.getString(R.string.notification_available_again, targetName),
                posted?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            )
        } finally {
            manager.cancel(tag, 0)
            repository.archiveSubstance(target)
            repository.archiveSubstance(source)
        }
    }

    private suspend fun create(repository: SostanzeRepository, name: String): Long =
        (repository.saveSubstance(SubstanceEntity(
            name = name, type = SubstanceTypes.FARMACO,
            stockCurrent = 10.0, stockUnit = "mg", dosePerIntake = 1.0, doseUnit = "mg",
            dailyFrequency = 1, startEpochDay = LocalDate.now().toEpochDay(), forever = true, prn = true,
        )) as SubstanceSaveOutcome.Saved).id
}
