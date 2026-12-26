package com.gernalix.common.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gernalix.common.backup.BackupEngine
import com.gernalix.common.backup.BackupStatus
import com.gernalix.common.storage.HistoryEvent
import com.gernalix.common.storage.ProfileList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class SettingsSnapshot(
    val profiles: ProfileList,
    val revision: String,
    val serviceScope: String,
    val backup: BackupStatus,
    val services: Map<ServiceOption, Boolean>,
)

internal data class ScreenState(
    val snapshot: SettingsSnapshot? = null,
    val busy: Boolean = false,
    val message: Int? = null,
    val history: List<HistoryEvent> = emptyList(),
    val moreHistory: Boolean = true,
    val historyQuery: String = "",
    val loadedHistory: Boolean = false,
)

internal class SettingsModel(app: Application) : AndroidViewModel(app) {
    private val host = getApplication<SettingsApplication>()
    private val view = MutableStateFlow(ScreenState())
    val state = view.asStateFlow()

    init { refresh() }

    fun refresh() = execute()
    fun clearMessage() { view.value = view.value.copy(message = null) }

    /** A long-running export keeps its captured policy. The user can change the next one immediately. */
    fun policy(success: Int, error: Int = R.string.change_failed, command: BackupEngine.() -> Unit) {
        viewModelScope.launch {
            try {
                val status = withContext(Dispatchers.IO) {
                    host.backups.command()
                    host.backups.status()
                }
                val old = view.value
                view.value = old.copy(snapshot = old.snapshot?.copy(backup = status), message = success)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { view.value = view.value.copy(message = error) }
        }
    }

    fun execute(
        success: Int? = null,
        error: Int = R.string.change_failed,
        command: BackupEngine.() -> Unit = {},
    ) {
        if (view.value.busy) return
        view.value = view.value.copy(busy = true)
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    host.backups.command()
                    success
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { error }
            }
            val snapshot = withContext(Dispatchers.IO) {
                try {
                    val engine = host.backups
                    SettingsSnapshot(engine.profiles.profiles(), engine.profiles.revision(),
                        engine.profiles.serviceScope(), engine.status(), host.options.associateWith { it.enabled(host) })
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }
            val old = view.value
            view.value = if (snapshot == null) ScreenState(message = R.string.read_failed)
                else if (old.snapshot?.revision != snapshot.revision)
                    ScreenState(snapshot, message = result)
                else old.copy(snapshot = snapshot, message = result ?: old.message, busy = false)
        }
    }

    fun history(reset: Boolean, query: String = view.value.historyQuery) {
        val current = view.value
        val id = current.snapshot?.profiles?.active?.id ?: return
        if (current.busy || (!reset && !current.moreHistory)) return
        if (reset && current.loadedHistory && current.historyQuery == query) return
        view.value = current.copy(busy = true)
        viewModelScope.launch {
            val previous = if (reset) emptyList() else current.history
            try {
                val rows = withContext(Dispatchers.IO) {
                    host.backups.profiles.history(id, previous.lastOrNull(), 50, query)
                }
                view.value = view.value.copy(busy = false, history = previous + rows, moreHistory = rows.size == 50,
                    historyQuery = query, loadedHistory = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { view.value = view.value.copy(busy = false, message = R.string.read_failed) }
        }
    }
}
