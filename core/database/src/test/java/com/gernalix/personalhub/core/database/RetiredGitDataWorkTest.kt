package com.gernalix.personalhub.core.database

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataRecoveryWorker
import com.gernalix.personalhub.core.database.capsules.gitdata.GitDataSyncWorker
import com.gernalix.personalhub.core.database.capsules.history.RetiredGitDataWork
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RetiredGitDataWorkTest {
    @Test fun persistedLegacyJobsAreCancelledWithoutAReplacementAndOtherWorkSurvives() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val manager = runCatching { WorkManager.getInstance(context) }.getOrElse {
            WorkManager.initialize(context, Configuration.Builder().build())
            WorkManager.getInstance(context)
        }
        val sync = OneTimeWorkRequestBuilder<GitDataSyncWorker>().setInitialDelay(1, TimeUnit.DAYS).build()
        val recovery = PeriodicWorkRequestBuilder<GitDataRecoveryWorker>(15, TimeUnit.MINUTES)
            .setInitialDelay(1, TimeUnit.DAYS).build()
        val other = OneTimeWorkRequestBuilder<GitDataSyncWorker>().setInitialDelay(1, TimeUnit.DAYS).build()
        manager.enqueueUniqueWork("personalhub-git-data-sync", ExistingWorkPolicy.KEEP, sync).result.get(10, TimeUnit.SECONDS)
        manager.enqueueUniquePeriodicWork("personalhub-git-data-recovery", ExistingPeriodicWorkPolicy.KEEP, recovery).result.get(10, TimeUnit.SECONDS)
        manager.enqueueUniqueWork("unrelated-existing-work", ExistingWorkPolicy.KEEP, other).result.get(10, TimeUnit.SECONDS)
        repeat(2) { RetiredGitDataWork.cancel(context).forEach { it.result.get(10, TimeUnit.SECONDS) } }
        assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfoById(sync.id).get(10, TimeUnit.SECONDS)!!.state)
        assertEquals(WorkInfo.State.CANCELLED, manager.getWorkInfoById(recovery.id).get(10, TimeUnit.SECONDS)!!.state)
        assertEquals(WorkInfo.State.ENQUEUED, manager.getWorkInfoById(other.id).get(10, TimeUnit.SECONDS)!!.state)
        assertEquals(listOf(sync.id), manager.getWorkInfosForUniqueWork("personalhub-git-data-sync").get(10, TimeUnit.SECONDS).map { it.id })
        assertEquals(listOf(recovery.id), manager.getWorkInfosForUniqueWork("personalhub-git-data-recovery").get(10, TimeUnit.SECONDS).map { it.id })
    }
}
