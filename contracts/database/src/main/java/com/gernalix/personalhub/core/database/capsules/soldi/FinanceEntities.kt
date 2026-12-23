package com.gernalix.personalhub.core.database.capsules.soldi

import androidx.room.ColumnInfo
import androidx.room.Relation
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Ignore
import androidx.room.PrimaryKey
import com.gernalix.luoghi.data.PlaceEntity

@Entity(tableName = "finance_products", indices = [Index(value = ["name"], unique = true), Index(value = ["uuid"], unique = true)])
data class FinanceProduct(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val uuid: String = java.util.UUID.randomUUID().toString(),
)

@Entity(tableName = "finance_titles", indices = [Index(value = ["canonical_id"], unique = true), Index(value = ["name"], unique = true)])
data class FinanceTitle(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String,
    @ColumnInfo(name = "canonical_id", defaultValue = "''") val canonicalId: String = "",
)

@Entity(tableName = "finance_chains", indices = [Index(value = ["canonical_id"], unique = true), Index(value = ["name"], unique = true)])
data class FinanceChain(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String,
    @ColumnInfo(name = "canonical_id", defaultValue = "''") val canonicalId: String = "",
)

@Entity(
    tableName = "finance_stores",
    indices = [Index("chainId")],
    foreignKeys = [
        ForeignKey(entity = PlaceEntity::class, parentColumns = ["uuid"], childColumns = ["placeId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = FinanceChain::class, parentColumns = ["id"], childColumns = ["chainId"], onDelete = ForeignKey.RESTRICT),
    ],
)
data class FinanceStore(@PrimaryKey val placeId: String, val chainId: Long?)

@Entity(
    tableName = "finance_transactions",
    indices = [
        Index("accountId"), Index(value = ["uuid"], unique = true), Index("titleId"),
        Index("chainId"), Index("placeId"), Index("occurredAt"), Index("personId"), Index("macroId"),
        Index("recurrenceId"), Index(value = ["recurrenceId", "occurrenceKey"], unique = false),
        Index("reminderAt"),
    ],
    foreignKeys = [
        ForeignKey(entity = FinanceAccount::class, parentColumns = ["id"], childColumns = ["accountId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = FinanceTitle::class, parentColumns = ["id"], childColumns = ["titleId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = FinanceChain::class, parentColumns = ["id"], childColumns = ["chainId"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(entity = PlaceEntity::class, parentColumns = ["uuid"], childColumns = ["placeId"], onDelete = ForeignKey.RESTRICT),
    ],
)
data class FinanceTransaction(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: String,
    val uuid: String = java.util.UUID.randomUUID().toString(),
    val titleId: Long?,
    val amount: String,
    val currency: String,
    val chainId: Long?,
    val placeId: String?,
    val fromReceipt: Boolean = false,
    val notes: String,
    val occurredAt: Long,
    val createdAt: Long,
    val updatedAt: Long,
    @ColumnInfo(defaultValue = "NULL") val personId: Long? = null,
    @ColumnInfo(defaultValue = "NULL") val macroId: String? = null,
    @ColumnInfo(defaultValue = "NULL") val recurrenceId: String? = null,
    @ColumnInfo(defaultValue = "NULL") val occurrenceKey: String? = null,
    @ColumnInfo(defaultValue = "NULL") val reminderAt: Long? = null,
    @ColumnInfo(name = "person_canonical_id") val personCanonicalId: String? = null,
)

@Entity(tableName = "finance_tags", indices = [Index(value = ["canonical_id"], unique = true), Index(value = ["name"], unique = true)])
data class FinanceTag(@PrimaryKey(autoGenerate = true) val id: Long = 0, val name: String,
    @ColumnInfo(name = "canonical_id", defaultValue = "''") val canonicalId: String = "",
)

@Entity(
    tableName = "finance_transaction_tags",
    primaryKeys = ["transactionId", "tagId"],
    indices = [Index("tagId")],
    foreignKeys = [
        ForeignKey(entity = FinanceTransaction::class, parentColumns = ["id"], childColumns = ["transactionId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = FinanceTag::class, parentColumns = ["id"], childColumns = ["tagId"], onDelete = ForeignKey.RESTRICT),
    ],
)
data class FinanceTransactionTag(val transactionId: Long, val tagId: Long)

@Entity(
    tableName = "finance_transfers",
    indices = [Index(value = ["sourceTransactionId"], unique = true), Index(value = ["targetTransactionId"], unique = true)],
    foreignKeys = [
        ForeignKey(entity = FinanceTransaction::class, parentColumns = ["id"], childColumns = ["sourceTransactionId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = FinanceTransaction::class, parentColumns = ["id"], childColumns = ["targetTransactionId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class FinanceTransfer(
    @PrimaryKey val id: String = java.util.UUID.randomUUID().toString(),
    val sourceTransactionId: Long,
    val targetTransactionId: Long,
    val quotedRate: String? = null,
    val feeAmount: String? = null,
    val feeCurrency: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "finance_macros",
    indices = [Index("accountId"), Index("occurredAt")],
    foreignKeys = [ForeignKey(entity = FinanceAccount::class, parentColumns = ["id"], childColumns = ["accountId"], onDelete = ForeignKey.RESTRICT)],
)
data class FinanceMacro(
    @PrimaryKey val id: String = java.util.UUID.randomUUID().toString(),
    val title: String,
    val accountId: String,
    val currency: String,
    val occurredAt: Long,
    val notes: String = "",
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "finance_recurrences",
    indices = [Index("accountId"), Index("targetAccountId"), Index("enabled"), Index("startDate")],
    foreignKeys = [ForeignKey(entity = FinanceAccount::class, parentColumns = ["id"], childColumns = ["accountId"], onDelete = ForeignKey.RESTRICT)],
)
data class FinanceRecurrence(
    @PrimaryKey val id: String = java.util.UUID.randomUUID().toString(),
    val title: String,
    val amount: String,
    val currency: String,
    val accountId: String,
    val personId: Long? = null,
    val chain: String = "",
    val placeId: String? = null,
    val notes: String = "",
    val dayOfMonth: Int? = null,
    val lastBusinessDay: Boolean = false,
    val startDate: String,
    val endDate: String? = null,
    val reminderDaysBefore: Int? = null,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val kind: String = "EXPENSE",
    val targetAccountId: String? = null,
    val targetAmount: String? = null,
    val quotedRate: String? = null,
    val feeAmount: String? = null,
    val feeCurrency: String? = null,
    @ColumnInfo(name = "person_canonical_id") val personCanonicalId: String? = null,
) {
    @Ignore var category: String = ""
}

@Entity(
    tableName = "finance_recurrence_tags",
    primaryKeys = ["recurrenceId", "tagId"],
    indices = [Index("tagId")],
    foreignKeys = [
        ForeignKey(entity = FinanceRecurrence::class, parentColumns = ["id"], childColumns = ["recurrenceId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = FinanceTag::class, parentColumns = ["id"], childColumns = ["tagId"], onDelete = ForeignKey.RESTRICT),
    ],
)
data class FinanceRecurrenceTag(val recurrenceId: String, val tagId: Long)

@Entity(
    tableName = "finance_recurrence_overrides",
    primaryKeys = ["recurrenceId", "occurrenceDate"],
    indices = [Index("transactionId")],
    foreignKeys = [
        ForeignKey(entity = FinanceRecurrence::class, parentColumns = ["id"], childColumns = ["recurrenceId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = FinanceTransaction::class, parentColumns = ["id"], childColumns = ["transactionId"], onDelete = ForeignKey.SET_NULL),
    ],
)
data class FinanceRecurrenceOverride(
    val recurrenceId: String,
    val occurrenceDate: String,
    val amount: String? = null,
    val targetAmount: String? = null,
    val skipped: Boolean = false,
    val transactionId: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Entity(
    tableName = "finance_attachments",
    indices = [Index("transactionId")],
    foreignKeys = [ForeignKey(entity = FinanceTransaction::class, parentColumns = ["id"], childColumns = ["transactionId"], onDelete = ForeignKey.CASCADE)],
)
data class FinanceAttachment(
    @PrimaryKey val id: String = java.util.UUID.randomUUID().toString(),
    val transactionId: Long,
    val kind: String,
    val uri: String,
    val title: String = "",
    val mimeType: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
)


@Entity(
    tableName = "finance_photo_index",
    indices = [Index("transactionId"), Index("status"), Index(value = ["modelId", "modelVersion"])],
    foreignKeys = [
        ForeignKey(entity = FinanceAttachment::class, parentColumns = ["id"], childColumns = ["attachmentId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = FinanceTransaction::class, parentColumns = ["id"], childColumns = ["transactionId"], onDelete = ForeignKey.CASCADE),
    ],
)
data class FinancePhotoIndex(
    @PrimaryKey val attachmentId: String,
    val transactionId: Long,
    val sourceRef: String,
    val sourceHash: String,
    val modelId: String,
    val modelVersion: String,
    val embedding: ByteArray? = null,
    val ocrText: String = "",
    val labels: String = "",
    val status: String,
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

data class FinancePhotoSearchEntry(
    val attachmentId: String,
    val transactionId: Long,
    val sourceHash: String,
    val modelId: String,
    val modelVersion: String,
    val ocrText: String,
    val labels: String,
    val hasReadyEmbedding: Boolean,
)

data class FinancePhotoSearchVector(
    val attachmentId: String,
    val transactionId: Long,
    val sourceHash: String,
    val embedding: ByteArray,
)

@Entity(
    tableName = "finance_owned_items",
    indices = [Index("sourceTransactionId"), Index("primaryAttachmentId")],
    foreignKeys = [
        ForeignKey(entity = FinanceTransaction::class, parentColumns = ["id"], childColumns = ["sourceTransactionId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = FinanceAttachment::class, parentColumns = ["id"], childColumns = ["primaryAttachmentId"], onDelete = ForeignKey.SET_NULL),
    ],
)
data class FinanceOwnedItem(
    @PrimaryKey val uuid: String = java.util.UUID.randomUUID().toString(),
    val sourceTransactionId: Long,
    val name: String,
    val primaryAttachmentId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val archivedAt: Long? = null,
    val disposedAt: Long? = null,
)

data class TransactionView(
    @Embedded val value: FinanceTransaction,
    val title: String,
    val chain: String?,
    val place: String?,
    val person: String? = null,
    val category: String = "",
    @Relation(parentColumn = "id", entityColumn = "transactionId")
    val lineItems: List<FinanceLineItem> = emptyList(),
)

data class FinanceRecurrenceView(
    @Embedded val value: FinanceRecurrence,
    val category: String = "",
)

data class PlaceChoice(val id: String, val name: String)
data class PersonChoice(val id: Long, val publicId: String?, val name: String)

@Entity(tableName = "finance_accounts")
data class FinanceAccount(
    @PrimaryKey val id: String = java.util.UUID.randomUUID().toString(),
    val name: String,
    val currency: String,
    val openingBalance: String = "0",
    val openedAt: Long = 0L,
    val included: Boolean = true,
)

data class TagTotalRow(val name: String, val total: String)

/** Purchased rows never post to the ledger; unit price and quantity are independent of its total. */
@Entity(tableName = "finance_line_items", indices = [Index("transactionId"), Index("productId"), Index(value = ["uuid"], unique = true)],
    foreignKeys = [
        ForeignKey(entity = FinanceTransaction::class, parentColumns = ["id"], childColumns = ["transactionId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = FinanceProduct::class, parentColumns = ["id"], childColumns = ["productId"], onDelete = ForeignKey.RESTRICT),
    ])
data class FinanceLineItem(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val transactionId: Long,
    val name: String,
    val quantity: String,
    val unitPrice: String,
    val productId: Long? = null,
    val uuid: String = java.util.UUID.randomUUID().toString(),
)

/** Local card details included in database exports. */
@Entity(tableName = "finance_cards", indices = [Index("accountId")], foreignKeys = [
    ForeignKey(entity = FinanceAccount::class, parentColumns = ["id"], childColumns = ["accountId"], onDelete = ForeignKey.SET_NULL),
])
data class FinanceCard(
    @PrimaryKey val id: String = java.util.UUID.randomUUID().toString(),
    val name: String,
    val network: String,
    val bank: String,
    val accountId: String?,
    val lastFour: String,
    val expiry: String,
    val manualStatus: String,
    val number: String?,
) {
    override fun toString(): String = "FinanceCard(redacted)"
}
