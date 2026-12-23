package com.supercontacts.app.ui.contacts

import android.content.ContentResolver
import android.net.Uri
import com.supercontacts.app.data.repository.ContactCustomFieldDraft
import com.supercontacts.app.data.repository.ContactDetail
import com.supercontacts.app.data.repository.ContactEditBaseline
import com.supercontacts.app.data.repository.ContactInput
import com.supercontacts.app.data.repository.PeoplePhotoBinding
import com.supercontacts.app.data.repository.ContactStats
import com.supercontacts.app.data.repository.ContactsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ContactDetailState(
    val detail: ContactDetail? = null,
    val contactStats: ContactStats? = null,
)

class ContactDetailCapsule(
    private val repository: ContactsRepository,
    private val contentResolver: ContentResolver,
    private val status: ContactOperationStatusCapsule,
    private val scope: CoroutineScope,
) : ContactDetailOwner {
    private val mutableState = MutableStateFlow(ContactDetailState())
    private var detailJob: Job? = null
    private var contactStatsJob: Job? = null

    override val state: StateFlow<ContactDetailState> = mutableState.asStateFlow()

    override val currentContactId: Long?
        get() = mutableState.value.detail?.id

    override suspend fun findContactIdByPublicId(publicId: String): Long? = repository.findContactIdByPublicId(publicId)

    override suspend fun findContactIdByPhone(number: String): Long? = repository.findContactIdByPhone(number)

    override fun observeContact(contactId: Long) {
        clearDetail()
        detailJob = scope.launch {
            repository.getContactById(contactId).collect { contact ->
                ensureActive()
                mutableState.update { it.copy(detail = contact) }
            }
        }
        contactStatsJob = scope.launch {
            repository.getContactStats(contactId).collect { stats ->
                ensureActive()
                mutableState.update { it.copy(contactStats = stats) }
            }
        }
    }

    override fun clearDetail() {
        detailJob?.cancel()
        detailJob = null
        contactStatsJob?.cancel()
        contactStatsJob = null
        mutableState.value = ContactDetailState()
    }

    override fun createContact(input: ContactInput, onResult: (Long?) -> Unit) =
        saveContact(onResult) { repository.createContact(input) }

    override fun saveContactPhoto(
        sourceUri: Uri,
        onSaved: (String) -> Unit,
    ) {
        scope.launch {
            status.setSaving(true)
            status.setError(null)
            runCatching {
                PeoplePhotoBinding.importOriginal(contentResolver, sourceUri)
            }.onSuccess { path ->
                onSaved(path)
            }.onFailure { error ->
                status.setError(error.message ?: "Photo could not be saved.")
            }
            status.setSaving(false)
        }
    }

    override fun saveContactPhotoForContact(
        contactId: Long,
        sourceUri: Uri,
        onSaved: (String) -> Unit,
    ) {
        scope.launch {
            status.setSaving(true)
            status.setError(null)
            runCatching {
                PeoplePhotoBinding.importOriginal(contentResolver, sourceUri)
            }.onSuccess { path ->
                onSaved(path)
            }.onFailure { error ->
                status.setError(error.message ?: "Photo could not be saved.")
            }
            status.setSaving(false)
        }
    }

    override fun deleteUnusedContactPhoto(path: String) {
        scope.launch {
            runCatching {
                PeoplePhotoBinding.discard(path)
            }
        }
    }

    override fun updateContact(original: ContactEditBaseline, input: ContactInput, onResult: (Long?) -> Unit) =
        saveContact(onResult) {
            val cleanup = repository.updateContact(original, input)
            cleanup.oldPhotoPath?.let(PeoplePhotoBinding::discard)
            original.id
        }

    private fun saveContact(onResult: (Long?) -> Unit, persist: suspend () -> Long) {
        scope.launch {
            status.setSaving(true)
            status.setError(null)
            val result = try {
                persist()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                status.setError(error.message ?: "Operation failed.")
                null
            } finally {
                status.setSaving(false)
            }
            onResult(result)
        }
    }

    override fun updateContactPhoto(contactId: Long, photoPath: String, onUpdated: () -> Unit) {
        scope.launch {
            status.setSaving(true)
            status.setError(null)
            runCatching {
                val cleanup = repository.updateContactPhoto(contactId, photoPath)
                cleanup.oldPhotoPath?.let(PeoplePhotoBinding::discard)
                onUpdated()
            }.onFailure { error ->
                PeoplePhotoBinding.discard(photoPath)
                status.setError(error.message ?: "Operation failed.")
            }
            status.setSaving(false)
        }
    }

    override fun updateFieldDescription(fieldId: Long, description: String) {
        scope.launch {
            status.save {
                repository.updateFieldDescription(fieldId, description)
            }
        }
    }

    override fun saveCustomField(contactId: Long, fieldId: String?, draft: ContactCustomFieldDraft, onResult: (String?) -> Unit) =
        customFieldOperation(onResult) { repository.saveCustomField(contactId, fieldId, draft) }

    override fun deleteCustomField(contactId: Long, fieldId: String, confirmedUniversal: Boolean, onResult: (String?) -> Unit) =
        customFieldOperation(onResult) { repository.deleteCustomField(contactId, fieldId, confirmedUniversal) }

    override fun moveCustomField(contactId: Long, fieldId: String, direction: Int) {
        scope.launch { status.save { repository.moveCustomField(contactId, fieldId, direction) } }
    }

    private fun customFieldOperation(onResult: (String?) -> Unit, operation: suspend () -> Unit) {
        scope.launch {
            status.setSaving(true)
            status.setError(null)
            val error = try {
                operation()
                null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure.message ?: "Operation failed."
            } finally {
                status.setSaving(false)
            }
            onResult(error)
        }
    }

    override suspend fun prepareContactEditor(contactId: Long) = repository.ensureFieldDescriptionTargets(contactId)

    override fun deleteContact(contactId: Long, onDeleted: () -> Unit) {
        scope.launch {
            status.save {
                repository.deleteContact(contactId)
                onDeleted()
            }
        }
    }

    override fun recordContactOpen(contactId: Long) {
        scope.launch {
            runCatching {
                repository.recordContactOpen(contactId)
            }
        }
    }

    override fun recordFieldOpen(contactId: Long, fieldType: String) {
        scope.launch {
            runCatching {
                repository.recordFieldOpen(contactId, fieldType)
            }
        }
    }

}
