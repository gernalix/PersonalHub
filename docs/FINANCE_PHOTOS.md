# Soldi transaction photos

## Current storage contract

Transactions, transfers and products accept photos as new attachments. The editor uses the shared image picker. Saving a new photo validates the image header in the same stream used to store its original bytes, including photos supplied by HTTPS. A PDF or a renamed non-image cannot be saved as a photo. Existing document rows remain available. The file restriction does not change statement imports, receipt processing or backup restoration.

A photo is a `finance_attachments` row. New original image bytes are captured at save time in the existing chunked SQLite backup tables, in the same transaction as the attachment. Both granted SAF `content://` sources and HTTPS photo URLs are supported; a failed capture fails the save. The original source is retained for provenance. On opening Soldi, accessible legacy references are captured individually; failures leave their original references intact for recovery.

A purchased line item's photo uses `PHOTO_ITEM:<line UUID>` and belongs to the same parent transaction. Line UUIDs survive edits and reordering; deleting a line removes its photo. Existing transaction photos remain transaction photos and are never assigned to a product. No Room schema change is needed: the existing attachment, stable line UUID and BLOB chunk structures are reused; the semantic association is documented in `DATABASE_RELATIONS`.

Remote storage is provider-agnostic. PersonalHub must not make Imgur, Telegram, or any other image-sharing service the canonical archive. A future object-storage integration may upload originals, but its provider and credentials are separate from the finance schema.

## Fast ledger previews

Soldi uses Coil and the shared square thumbnail component for image loading. Ledger rows request only the displayed preview size; Coil performs downsampling and uses its memory/disk caches. Expanded purchases show each product's own photo or a placeholder.

Transaction rows render the first photo attachment as a square preview. `ContentScale.Crop` is presentation-only: it center-crops inside the square while leaving the original image untouched. Manual preprocessing in Google Photos is not required. Non-photo transactions retain the existing symbolic leading icon.

Soldi Home exposes a 🔍 global search surface. Its filter is live, is not restricted to the currently selected month, and searches every persisted transaction field plus the resolved product/title, merchant, place, person, account, tags and attachment metadata. Search results open the canonical transaction editor.
This global Search is the single finance search surface; the older month-local inline search is removed to avoid two competing behaviors.

Inside Search, 📷 opens a photos-only gallery. The gallery contains only square image previews, with no transaction captions or metadata mixed into the grid. Every stored photo is represented independently; tapping any preview opens the transaction that owns that attachment. The gallery reuses the same cached/downsampled image loader as the ledger rather than decoding full-resolution originals while scrolling.

Legacy local attachments whose MIME type is `image/*` remain recognized as photos. New image picks are tagged `PHOTO_URI`; explicitly supplied remote photo URLs are tagged `PHOTO_URL`.

## Local semantic retrieval

Soldi indexes transaction and product photos in the background after the transaction has been saved. `finance_photo_index` stores the attachment identity, source hash, model identity/version, a compact 512-value embedding, optional local OCR text and status/error metadata. The provider reads captured originals before falling back to an accessible legacy reference.

The encoder is the quantized ONNX conversion of `onnx-community/TinyCLIP-ViT-8M-16-Text-3M-YFCC15M-ONNX`, pinned to revision `9463a9c508a344c837ffefe9d724f3827bf2dc79`. The 24,683,626-byte model and tokenizer are downloaded on demand into app-private storage; they are not packaged in the base APK. Both downloads are SHA-256 verified before use. The model card declares MIT and the upstream TinyCLIP license is MIT, copyright Microsoft Corporation; a copy of the notice is written beside the downloaded model.

The existing Soldi Search remains the only search surface. Normal transaction fields, tags and attachment metadata are combined with OCR text and local text-to-image similarity. Semantic-only matches show a visual-match score so the result is explainable rather than silently reordering the ledger.

“Trova questo oggetto” accepts either a temporary camera image or a gallery image, embeds it locally and compares it with the stored photo embeddings. It returns at most 10 candidates. The UI explicitly describes these as possible matches, never as a certain same-object identification. After the first model download and photo indexing, stored-history comparisons require no network access.

`finance_owned_items` is an optional layer over a source transaction. It stores an item UUID, name, source transaction and optional primary photo reference; price/date/merchant remain authoritative on the transaction. Deleting the primary photo clears only that reference, while deleting the source transaction deletes its owned-item rows.

## Performance and durability

The UI must remain usable with thousands of photographed transactions. Lists are lazy and previews are bounded. Deleting the image cache must be safe: previews can be regenerated from captured SQLite originals. An uncaptured, unreachable legacy source remains a recoverable reference and degrades to a placeholder without breaking the transaction row.

SAF exports include captured BLOB chunks. Legacy sources that were inaccessible during capture remain references, not verified backups; reconnect them before relying on an export.
