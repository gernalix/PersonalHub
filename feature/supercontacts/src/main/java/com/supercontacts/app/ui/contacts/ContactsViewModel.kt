package com.supercontacts.app.ui.contacts

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.supercontacts.app.data.repository.AddressAutocompleteRepository
import com.supercontacts.app.data.repository.AddressSuggestion
import com.supercontacts.app.data.repository.ContactCustomFieldDraft
import com.supercontacts.app.data.repository.ContactDuplicateCandidate
import com.supercontacts.app.data.repository.ContactEditBaseline
import com.supercontacts.app.data.repository.ContactHomeSort
import com.supercontacts.app.data.repository.ContactHomeSortState
import com.supercontacts.app.data.repository.ContactInput
import com.supercontacts.app.data.repository.ContactTag
import com.supercontacts.app.data.repository.ContactsRepository
import com.supercontacts.app.data.repository.HomePreferencesStore
import com.supercontacts.app.data.repository.InitiativeType
import com.supercontacts.app.data.repository.InitiativeUndoRequest
import com.supercontacts.app.data.repository.MessagingLinkVerificationStatus
import com.supercontacts.app.data.repository.ResolvedAddress
import com.supercontacts.app.data.repository.SavedSearch
import java.time.LocalDate
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

class ContactsViewModel(
    repository: ContactsRepository,
    homePreferencesStore: HomePreferencesStore,
    addressAutocompleteRepository: AddressAutocompleteRepository,
    contentResolver: ContentResolver,
) : ViewModel() {
    private val statusOwner = ContactOperationStatusCapsule()
    private val detailOwner = ContactDetailCapsule(
        repository = repository,
        contentResolver = contentResolver,
        status = statusOwner,
        scope = viewModelScope,
    )
    private val homeOwner = ContactHomeCapsule(
        repository = repository,
        homePreferencesStore = homePreferencesStore,
        scope = viewModelScope,
    )
    private val messagingOwner = ContactMessagingCapsule(
        repository = repository,
        status = statusOwner,
        scope = viewModelScope,
    )
    private val initiativeOwner = ContactInitiativeCapsule(
        repository = repository,
        status = statusOwner,
        currentContactId = { detailOwner.currentContactId },
        scope = viewModelScope,
    )
    private val suggestionOwner = ContactSuggestionCapsule(
        repository = repository,
        addressAutocompleteRepository = addressAutocompleteRepository,
        status = statusOwner,
        scope = viewModelScope,
    )
    private val duplicateOwner = ContactDuplicateCapsule(
        repository = repository,
        scope = viewModelScope,
    )

    val initiativeUndoRequests: SharedFlow<InitiativeUndoRequest> =
        initiativeOwner.initiativeUndoRequests

    val uiState: StateFlow<ContactsUiState> =
        combine(
            homeOwner.state,
            detailOwner.state,
            initiativeOwner.state,
            suggestionOwner.state,
            duplicateOwner.state,
            statusOwner.state,
        ) { values ->
            @Suppress("UNCHECKED_CAST")
            val home = values[0] as ContactHomeState
            val detail = values[1] as ContactDetailState
            val initiative = values[2] as ContactInitiativeState
            val suggestion = values[3] as ContactSuggestionState
            val duplicate = values[4] as ContactDuplicateState
            val status = values[5] as OperationStatusState
            ContactsUiState(
                searchQuery = home.searchQuery,
                activeTagFilters = home.activeTagFilters,
                availableHomeTags = home.availableHomeTags,
                savedSearches = home.savedSearches,
                homeSort = home.homeSort,
                contacts = home.contacts,
                detail = detail.detail,
                contactStats = detail.contactStats,
                homeInitiatives = initiative.homeInitiatives,
                contactInitiatives = initiative.contactInitiatives,
                contactInitiativeAscending = initiative.contactInitiativeAscending,
                globalInitiatives = initiative.globalInitiatives,
                globalInitiativeAscending = initiative.globalInitiativeAscending,
                initiativeCalendar = initiative.initiativeCalendar,
                selectedInitiativeDay = initiative.selectedInitiativeDay,
                initiativeDayDetails = initiative.initiativeDayDetails,
                tagSuggestions = suggestion.tagSuggestions,
                addressSuggestions = suggestion.addressSuggestions,
                addressAutocompleteMessage = suggestion.addressAutocompleteMessage,
                linkedPlace = suggestion.linkedPlace,
                linkedPlaceId = suggestion.linkedPlaceId,
                linkedPlaceMessage = suggestion.linkedPlaceMessage,
                fieldSuggestions = suggestion.fieldSuggestions,
                showAddedEdited = home.showAddedEdited,
                duplicateCandidates = duplicate.duplicateCandidates,
                isSaving = status.isSaving,
                errorMessage = status.errorMessage,
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = ContactsUiState(),
        )

    init {
    }

    fun setSearchQuery(query: String) = homeOwner.setSearchQuery(query)
    fun setActiveTagFilter(tag: ContactTag) = homeOwner.setActiveTagFilter(tag)
    fun setActiveTagFilters(tags: List<ContactTag>) = homeOwner.setActiveTagFilters(tags)
    fun clearTagFilter() = homeOwner.clearTagFilter()
    fun clearSearchAndTags() = homeOwner.clearSearchAndTags()
    fun saveCurrentSearch(title: String) = homeOwner.saveCurrentSearch(title)
    fun applySavedSearch(search: SavedSearch) = homeOwner.applySavedSearch(search)
    fun deleteSavedSearch(search: SavedSearch) = homeOwner.deleteSavedSearch(search)
    suspend fun findSavedSearchByPublicId(publicId: String): SavedSearch? = homeOwner.findSavedSearchByPublicId(publicId)
    fun addTagToContacts(contactIds: List<Long>, tagName: String) =
        homeOwner.addTagToContacts(contactIds, tagName)
    fun archiveContacts(contactIds: List<Long>) = homeOwner.archiveContacts(contactIds)
    fun setHomeSort(sort: ContactHomeSortState) = homeOwner.setHomeSort(sort)
    fun setHomeSortCriterion(criterion: ContactHomeSort) = homeOwner.setHomeSortCriterion(criterion)
    fun toggleHomeSortDirection() = homeOwner.toggleHomeSortDirection()
    fun setShowAddedEdited(show: Boolean) = homeOwner.setShowAddedEdited(show)

    suspend fun findContactIdByPublicId(publicId: String): Long? = detailOwner.findContactIdByPublicId(publicId)
    suspend fun findContactIdByPhone(number: String): Long? = detailOwner.findContactIdByPhone(number)
    fun observeContact(contactId: Long) = detailOwner.observeContact(contactId)
    fun clearDetail() = detailOwner.clearDetail()
    fun createContact(input: ContactInput, onResult: (Long?) -> Unit) =
        detailOwner.createContact(input, onResult)
    fun updateContact(original: ContactEditBaseline, input: ContactInput, onResult: (Long?) -> Unit) =
        detailOwner.updateContact(original, input, onResult)
    fun deleteContact(contactId: Long, onDeleted: () -> Unit) =
        detailOwner.deleteContact(contactId, onDeleted)
    fun recordContactOpen(contactId: Long) = detailOwner.recordContactOpen(contactId)
    fun recordFieldOpen(contactId: Long, fieldType: String) =
        detailOwner.recordFieldOpen(contactId, fieldType)
    suspend fun prepareContactEditor(contactId: Long) = detailOwner.prepareContactEditor(contactId)
    internal fun reportContactEditorFailure(error: Exception) = statusOwner.setError(error.message ?: "Operation failed.")
    fun updateFieldDescription(fieldId: Long, description: String) =
        detailOwner.updateFieldDescription(fieldId, description)
    fun saveCustomField(contactId: Long, fieldId: String?, draft: ContactCustomFieldDraft, onResult: (String?) -> Unit) =
        detailOwner.saveCustomField(contactId, fieldId, draft, onResult)
    fun deleteCustomField(contactId: Long, fieldId: String, confirmedUniversal: Boolean, onResult: (String?) -> Unit) =
        detailOwner.deleteCustomField(contactId, fieldId, confirmedUniversal, onResult)
    fun moveCustomField(contactId: Long, fieldId: String, direction: Int) =
        detailOwner.moveCustomField(contactId, fieldId, direction)
    fun saveContactPhoto(sourceUri: Uri, onSaved: (String) -> Unit) =
        detailOwner.saveContactPhoto(sourceUri, onSaved)
    fun saveContactPhotoForContact(
        contactId: Long,
        sourceUri: Uri,
        onSaved: (String) -> Unit,
    ) = detailOwner.saveContactPhotoForContact(contactId, sourceUri, onSaved)
    fun deleteUnusedContactPhoto(path: String) = detailOwner.deleteUnusedContactPhoto(path)
    fun updateContactPhoto(contactId: Long, photoPath: String, onUpdated: () -> Unit = {}) =
        detailOwner.updateContactPhoto(contactId, photoPath, onUpdated)

    fun scanMessagingLinks(contactId: Long) =
        messagingOwner.scanMessagingLinks(contactId)
    fun scanAllMessagingLinks() =
        messagingOwner.scanAllMessagingLinks()
    fun confirmMessagingLink(linkId: Long) =
        messagingOwner.updateMessagingLinkVerificationStatus(
            linkId,
            MessagingLinkVerificationStatus.ManuallyConfirmed,
        )
    fun rejectMessagingLink(linkId: Long) =
        messagingOwner.updateMessagingLinkVerificationStatus(
            linkId,
            MessagingLinkVerificationStatus.ManuallyRejected,
        )
    fun resetMessagingLinkVerification(linkId: Long) =
        messagingOwner.updateMessagingLinkVerificationStatus(
            linkId,
            MessagingLinkVerificationStatus.Unverified,
        )

    fun observeContactInitiatives(contactId: Long) = initiativeOwner.observeContactInitiatives(contactId)
    fun toggleContactInitiativeSort() = initiativeOwner.toggleContactInitiativeSort()
    fun clearContactInitiatives() = initiativeOwner.clearContactInitiatives()
    fun observeGlobalInitiatives() = initiativeOwner.observeGlobalInitiatives()
    fun toggleGlobalInitiativeSort() = initiativeOwner.toggleGlobalInitiativeSort()
    fun clearGlobalInitiatives() = initiativeOwner.clearGlobalInitiatives()
    fun observeInitiativeCalendar() = initiativeOwner.observeInitiativeCalendar()
    fun previousInitiativeMonth() = initiativeOwner.previousInitiativeMonth()
    fun nextInitiativeMonth() = initiativeOwner.nextInitiativeMonth()
    fun clearInitiativeCalendar() = initiativeOwner.clearInitiativeCalendar()
    fun selectInitiativeDay(date: LocalDate) = initiativeOwner.selectInitiativeDay(date)
    fun clearSelectedInitiativeDay() = initiativeOwner.clearSelectedInitiativeDay()
    fun recordInitiative(contactId: Long, initiativeType: InitiativeType, contactName: String) =
        initiativeOwner.recordInitiative(contactId, initiativeType, contactName)
    fun undoInitiative(initiativeId: Long) = initiativeOwner.undoInitiative(initiativeId)
    fun deleteInitiative(initiativeId: Long) = initiativeOwner.deleteInitiative(initiativeId)

    fun addTagToContact(contactId: Long, tagName: String) =
        suggestionOwner.addTagToContact(contactId, tagName)
    fun removeTagFromContact(contactId: Long, tagId: String) =
        suggestionOwner.removeTagFromContact(contactId, tagId)
    fun searchTagSuggestions(prefix: String) = suggestionOwner.searchTagSuggestions(prefix)
    fun clearTagSuggestions() = suggestionOwner.clearTagSuggestions()
    fun searchAddressSuggestions(query: String) = suggestionOwner.searchAddressSuggestions(query)
    fun resolveAddressSuggestion(suggestion: AddressSuggestion, onResolved: (ResolvedAddress) -> Unit) =
        suggestionOwner.resolveAddressSuggestion(suggestion, onResolved)
    fun resolveLinkedPlace(stableId: String?) = suggestionOwner.resolveLinkedPlace(stableId)
    fun clearAddressSuggestions() = suggestionOwner.clearAddressSuggestions()
    fun searchFieldSuggestions(fieldType: String, query: String) =
        suggestionOwner.searchFieldSuggestions(fieldType, query)
    fun clearFieldSuggestions(fieldType: String) = suggestionOwner.clearFieldSuggestions(fieldType)

    fun searchDuplicateCandidates(input: ContactInput, excludedContactId: Long?) =
        duplicateOwner.searchDuplicateCandidates(input, excludedContactId)
    suspend fun findStrongDuplicateBeforeSave(
        input: ContactInput,
        excludedContactId: Long?,
    ) = duplicateOwner.findStrongDuplicateBeforeSave(input, excludedContactId)
    fun clearDuplicateCandidates() = duplicateOwner.clearDuplicateCandidates()

    fun clearError() = statusOwner.clearError()

    class Factory(
        private val repository: ContactsRepository,
        private val homePreferencesStore: HomePreferencesStore,
        private val addressAutocompleteRepository: AddressAutocompleteRepository,
        private val contentResolver: ContentResolver,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(ContactsViewModel::class.java)) {
                return ContactsViewModel(
                    repository = repository,
                    homePreferencesStore = homePreferencesStore,
                    addressAutocompleteRepository = addressAutocompleteRepository,
                    contentResolver = contentResolver,
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
