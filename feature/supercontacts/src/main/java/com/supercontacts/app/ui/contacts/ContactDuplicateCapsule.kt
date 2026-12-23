package com.supercontacts.app.ui.contacts

import com.supercontacts.app.data.repository.ContactDuplicateCandidate
import com.supercontacts.app.data.repository.ContactInput
import com.supercontacts.app.data.repository.ContactsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class ContactDuplicateState(
    val duplicateCandidates: List<ContactDuplicateCandidate> = emptyList(),
)

class ContactDuplicateCapsule(
    private val repository: ContactsRepository,
    private val scope: CoroutineScope,
) : ContactDuplicateOwner {
    private val mutableState = MutableStateFlow(ContactDuplicateState())
    private var duplicateSearchJob: Job? = null

    override val state: StateFlow<ContactDuplicateState> = mutableState.asStateFlow()

    override fun searchDuplicateCandidates(input: ContactInput, excludedContactId: Long?) {
        duplicateSearchJob?.cancel()
        duplicateSearchJob = scope.launch {
            delay(300)
            val candidates = try {
                repository.findDuplicateCandidates(input, excludedContactId, limit = 5)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyList()
            }
            ensureActive()
            mutableState.value = ContactDuplicateState(candidates)
        }
    }

    override suspend fun findStrongDuplicateBeforeSave(
        input: ContactInput,
        excludedContactId: Long?,
    ): ContactDuplicateCandidate? = repository.findDuplicateCandidates(input, excludedContactId, limit = 5)
        .firstOrNull { it.hasStrongMatch }

    override fun clearDuplicateCandidates() {
        duplicateSearchJob?.cancel()
        mutableState.value = ContactDuplicateState()
    }
}
