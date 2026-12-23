package com.supercontacts.app.ui.contacts

import android.net.Uri
import com.supercontacts.app.data.repository.AddressSuggestion
import com.supercontacts.app.data.repository.ContactCustomFieldDraft
import com.supercontacts.app.data.repository.ContactDetail
import com.supercontacts.app.data.repository.ContactDuplicateCandidate
import com.supercontacts.app.data.repository.ContactFieldSuggestion
import com.supercontacts.app.data.repository.ContactHomeSortState
import com.supercontacts.app.data.repository.ContactInitiative
import com.supercontacts.app.data.repository.ContactStats
import com.supercontacts.app.data.repository.ContactSummary
import com.supercontacts.app.data.repository.ContactTag
import com.supercontacts.app.data.repository.GlobalContactInitiative
import com.supercontacts.app.data.repository.InitiativeCalendarState
import com.supercontacts.app.data.repository.InitiativeDayDetails
import com.supercontacts.app.data.repository.InitiativeType
import com.supercontacts.app.data.repository.InitiativeUndoRequest
import com.supercontacts.app.data.repository.ResolvedAddress
import com.supercontacts.app.data.repository.SavedSearch
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

data class ContactsUiState(
    val searchQuery: String = "",
    val activeTagFilters: List<ContactTag> = emptyList(),
    val availableHomeTags: List<ContactTag> = emptyList(),
    val savedSearches: List<SavedSearch> = emptyList(),
    val homeSort: ContactHomeSortState = ContactHomeSortState(),
    val contacts: List<ContactSummary> = emptyList(),
    val detail: ContactDetail? = null,
    val contactStats: ContactStats? = null,
    val homeInitiatives: List<GlobalContactInitiative> = emptyList(),
    val contactInitiatives: List<ContactInitiative> = emptyList(),
    val contactInitiativeAscending: Boolean = false,
    val globalInitiatives: List<GlobalContactInitiative> = emptyList(),
    val globalInitiativeAscending: Boolean = false,
    val initiativeCalendar: InitiativeCalendarState =
        InitiativeCalendarState(month = YearMonth.now(ZoneId.systemDefault())),
    val selectedInitiativeDay: LocalDate? = null,
    val initiativeDayDetails: InitiativeDayDetails? = null,
    val tagSuggestions: List<ContactTag> = emptyList(),
    val addressSuggestions: List<AddressSuggestion> = emptyList(),
    val addressAutocompleteMessage: String? = null,
    val linkedPlace: ResolvedAddress? = null,
    val linkedPlaceId: String? = null,
    val linkedPlaceMessage: String? = null,
    val fieldSuggestions: Map<String, List<ContactFieldSuggestion>> = emptyMap(),
    val showAddedEdited: Boolean = true,
    val duplicateCandidates: List<ContactDuplicateCandidate> = emptyList(),
    val isSaving: Boolean = false,
    val errorMessage: String? = null,
)

data class OperationStatusState(
    val isSaving: Boolean = false,
    val errorMessage: String? = null,
)

interface OperationStatusOwner {
    val state: StateFlow<OperationStatusState>
    fun clearError()
}

interface ContactHomeOwner {
    val state: StateFlow<ContactHomeState>
    fun setSearchQuery(query: String)
    fun setActiveTagFilter(tag: ContactTag)
    fun setActiveTagFilters(tags: List<ContactTag>)
    fun clearTagFilter()
    fun clearSearchAndTags()
    fun saveCurrentSearch(title: String)
    fun applySavedSearch(search: SavedSearch)
    fun deleteSavedSearch(search: SavedSearch)
    suspend fun findSavedSearchByPublicId(publicId: String): SavedSearch?
    fun addTagToContacts(contactIds: List<Long>, tagName: String)
    fun archiveContacts(contactIds: List<Long>)
    fun setHomeSort(sort: ContactHomeSortState)
    fun setHomeSortCriterion(criterion: com.supercontacts.app.data.repository.ContactHomeSort)
    fun toggleHomeSortDirection()
    fun setShowAddedEdited(show: Boolean)
}

interface ContactDetailOwner {
    val state: StateFlow<ContactDetailState>
    val currentContactId: Long?
    suspend fun findContactIdByPublicId(publicId: String): Long?
    suspend fun findContactIdByPhone(number: String): Long?
    fun observeContact(contactId: Long)
    fun clearDetail()
    fun createContact(input: com.supercontacts.app.data.repository.ContactInput, onResult: (Long?) -> Unit)
    fun updateContact(original: com.supercontacts.app.data.repository.ContactEditBaseline, input: com.supercontacts.app.data.repository.ContactInput, onResult: (Long?) -> Unit)
    fun deleteContact(contactId: Long, onDeleted: () -> Unit)
    fun recordContactOpen(contactId: Long)
    fun recordFieldOpen(contactId: Long, fieldType: String)
    suspend fun prepareContactEditor(contactId: Long)
    fun updateFieldDescription(fieldId: Long, description: String)
    fun saveCustomField(contactId: Long, fieldId: String?, draft: ContactCustomFieldDraft, onResult: (String?) -> Unit)
    fun deleteCustomField(contactId: Long, fieldId: String, confirmedUniversal: Boolean, onResult: (String?) -> Unit)
    fun moveCustomField(contactId: Long, fieldId: String, direction: Int)
    fun saveContactPhoto(sourceUri: Uri, onSaved: (String) -> Unit)
    fun saveContactPhotoForContact(
        contactId: Long,
        sourceUri: Uri,
        onSaved: (String) -> Unit,
    )
    fun deleteUnusedContactPhoto(path: String)
    fun updateContactPhoto(contactId: Long, photoPath: String, onUpdated: () -> Unit = {})
}

interface ContactMessagingOwner {
    fun scanMessagingLinks(contactId: Long)
    fun scanAllMessagingLinks()
    fun updateMessagingLinkVerificationStatus(linkId: Long, verificationStatus: String)
}

interface ContactInitiativeOwner {
    val state: StateFlow<ContactInitiativeState>
    val initiativeUndoRequests: SharedFlow<InitiativeUndoRequest>
    fun observeContactInitiatives(contactId: Long)
    fun toggleContactInitiativeSort()
    fun clearContactInitiatives()
    fun observeGlobalInitiatives()
    fun toggleGlobalInitiativeSort()
    fun clearGlobalInitiatives()
    fun observeInitiativeCalendar()
    fun previousInitiativeMonth()
    fun nextInitiativeMonth()
    fun clearInitiativeCalendar()
    fun selectInitiativeDay(date: LocalDate)
    fun clearSelectedInitiativeDay()
    fun recordInitiative(contactId: Long, initiativeType: InitiativeType, contactName: String)
    fun undoInitiative(initiativeId: Long)
    fun deleteInitiative(initiativeId: Long)
}

interface ContactSuggestionOwner {
    val state: StateFlow<ContactSuggestionState>
    fun addTagToContact(contactId: Long, tagName: String)
    fun removeTagFromContact(contactId: Long, tagId: String)
    fun searchTagSuggestions(prefix: String)
    fun clearTagSuggestions()
    fun searchAddressSuggestions(query: String)
    fun resolveAddressSuggestion(suggestion: AddressSuggestion, onResolved: (ResolvedAddress) -> Unit)
    fun resolveLinkedPlace(stableId: String?)
    fun clearAddressSuggestions()
    fun searchFieldSuggestions(fieldType: String, query: String)
    fun clearFieldSuggestions(fieldType: String)
}

interface ContactDuplicateOwner {
    val state: StateFlow<ContactDuplicateState>
    fun searchDuplicateCandidates(
        input: com.supercontacts.app.data.repository.ContactInput,
        excludedContactId: Long?,
    )
    suspend fun findStrongDuplicateBeforeSave(
        input: com.supercontacts.app.data.repository.ContactInput,
        excludedContactId: Long?,
    ): ContactDuplicateCandidate?
    fun clearDuplicateCandidates()
}
