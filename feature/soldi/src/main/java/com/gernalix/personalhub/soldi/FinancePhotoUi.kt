package com.gernalix.personalhub.soldi

import android.content.Context
import com.gernalix.personalhub.core.database.capsules.soldi.FinanceAttachment
import com.gernalix.personalhub.core.ui.photo.HubPhoto

/**
 * Finance binds canonical attachment rows to the shared photo engine.
 */
internal fun FinanceAttachment.isDisplayPhoto(): Boolean =
    kind == "PHOTO_URI" ||
        kind == "PHOTO_URL" ||
        kind.startsWith("PHOTO_ITEM:") ||
        mimeType?.startsWith("image/", ignoreCase = true) == true

internal fun preferredTransactionPhoto(attachments: List<FinanceAttachment>): FinanceAttachment? =
    attachments.firstOrNull { it.isDisplayPhoto() && !it.kind.startsWith("PHOTO_ITEM:") }

internal fun productPhoto(attachments: List<FinanceAttachment>, lineUuid: String): FinanceAttachment? =
    attachments.singleOrNull { it.kind == "PHOTO_ITEM:$lineUuid" }

internal fun FinanceAttachment.toHubPhoto(context: Context? = null): HubPhoto = HubPhoto(
    id, transactionId.toString(), uri, title.takeIf(String::isNotBlank) ?: "Transaction photo",
    loaderData = context?.let { SoldiAttachmentProvider.reference(it, id, uri) } ?: uri,
)
