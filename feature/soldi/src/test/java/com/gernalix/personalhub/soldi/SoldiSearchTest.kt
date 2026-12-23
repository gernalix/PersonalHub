package com.gernalix.personalhub.soldi

import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAccount
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAttachment
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceOwnedItem
import com.gernalix.personalhub.core.database.capsules.soldi.FinancePhotoSearchEntry
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceTransaction
import com.gernalix.personalhub.core.database.capsules.soldi.TransactionView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoldiSearchTest {
    private val row = TransactionView(
        value = FinanceTransaction(
            id = 42,
            accountId = "acc-1",
            uuid = "tx-jacket-uuid",
            titleId = null,
            amount = "-1299",
            currency = "DKK",
            chainId = 9,
            placeId = "place-1",
            notes = "winter purchase",
            occurredAt = 1_790_000_000_000,
            createdAt = 1_790_000_000_100,
            updatedAt = 1_790_000_000_200,
            personId = 12,
            macroId = "macro-2",
            recurrenceId = null,
            occurrenceKey = null,
            reminderAt = null,
        ),
        title = "Black jacket",
        chain = "Outdoor Shop",
        place = "Copenhagen",
        person = "Alex",
        category = "Clothing",
    )

    private val account = FinanceAccount(
        id = "acc-1",
        name = "Revolut",
        currency = "DKK",
    )

    private val photo = FinanceAttachment(
        id = "photo-1",
        transactionId = 42,
        kind = "PHOTO_URL",
        uri = "https://storage.example/jacket.jpg",
        title = "front view",
        mimeType = "image/jpeg",
        createdAt = 1_790_000_000_300,
    )

    @Test
    fun searchesAcrossJoinedAndPersistedFields() {
        assertTrue(FinanceSearchQuery("jacket").matches(row, listOf("wardrobe"), account, listOf(photo)))
        assertTrue(FinanceSearchQuery("outdoor clothing").matches(row, listOf("wardrobe"), account, listOf(photo)))
        assertTrue(FinanceSearchQuery("revolut").matches(row, listOf("wardrobe"), account, listOf(photo)))
        assertTrue(FinanceSearchQuery("wardrobe").matches(row, listOf("wardrobe"), account, listOf(photo)))
        assertTrue(FinanceSearchQuery("tx-jacket-uuid").matches(row, emptyList(), account, listOf(photo)))
        assertTrue(FinanceSearchQuery("1299").matches(row, emptyList(), account, listOf(photo)))
        assertTrue(FinanceSearchQuery("front view").matches(row, emptyList(), account, listOf(photo)))
        assertTrue(FinanceSearchQuery("image/jpeg").matches(row, emptyList(), account, listOf(photo)))
    }

    @Test
    fun allQueryTokensMustMatchSomewhereInTheTransactionDocument() {
        assertTrue(FinanceSearchQuery("black revolut copenhagen").matches(row, emptyList(), account, listOf(photo)))
        assertFalse(FinanceSearchQuery("black stockholm").matches(row, emptyList(), account, listOf(photo)))
    }

    @Test
    fun blankQueryReturnsAllTransactionsForLiveFiltering() {
        assertTrue(FinanceSearchQuery("").matches(row, emptyList(), account, emptyList()))
    }

    @Test
    fun visualTextMatchesStayActiveWhenOpeningTheGallery() {
        assertTrue(SoldiSearchMode.SEARCH.usesTextQuery("jacket"))
        assertTrue(SoldiSearchMode.PHOTOS.usesTextQuery("jacket"))
        assertFalse(SoldiSearchMode.PHOTOS.usesTextQuery("  "))
        assertFalse(SoldiSearchMode.OBJECT.usesTextQuery("jacket"))
    }

    @Test
    fun searchesOcrAndOwnedItemNames() {
        val index = FinancePhotoSearchEntry(
            attachmentId = "photo-1",
            transactionId = 42,
            sourceHash = "hash",
            modelId = "model",
            modelVersion = "v1",
            ocrText = "NORTH FACE SUMMIT",
            labels = "",
            hasReadyEmbedding = true,
        )
        val item = FinanceOwnedItem(
            uuid = "owned-1",
            sourceTransactionId = 42,
            name = "Giubbotto nero",
            primaryAttachmentId = "photo-1",
        )
        assertTrue(
            FinanceSearchQuery("summit").matches(
                row,
                emptyList(),
                account,
                listOf(photo),
                photoSearchEntries = listOf(index),
            ),
        )
        assertTrue(
            FinanceSearchQuery("giubbotto").matches(
                row,
                emptyList(),
                account,
                listOf(photo),
                ownedItems = listOf(item),
            ),
        )
    }

    @Test fun supportsTagAndOrNotAndUntaggedFilters() {
        assertTrue(FinanceSearchQuery("#wardrobe").matches(row, listOf("wardrobe", "winter"), account, listOf(photo)))
        assertTrue(FinanceSearchQuery("#missing OR #winter").matches(row, listOf("wardrobe", "winter"), account, listOf(photo)))
        assertFalse(FinanceSearchQuery("#wardrobe -#winter").matches(row, listOf("wardrobe", "winter"), account, listOf(photo)))
        assertTrue(FinanceSearchQuery("no:tags").matches(row, emptyList(), account, listOf(photo)))
        assertFalse(FinanceSearchQuery("no:tags").matches(row, listOf("wardrobe"), account, listOf(photo)))
    }
}
