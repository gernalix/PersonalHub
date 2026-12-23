# Soldi v2

Soldi v2 implements the approved PersonalHub finance UX while keeping the visual system original to PersonalHub. My Budget Book was used only as functional inspiration; no proprietary assets, branding, copied code, or pixel-identical screen reproduction are used.

## Ledger model

- Expenses and income are ordinary finance transactions.
- A transfer is one logical operation backed by two linked ledger legs. Same-currency transfers are neutral movement between accounts. Cross-currency transfers preserve both source and destination amounts plus optional quoted FX rate and fee metadata.
- The effective FX rate is derived from the actual received amount divided by the source amount; it is deliberately distinct from the quoted rate.
- Historical v2 used macro/microtransactions for receipts. For current receipt work use [one payment with non-posting purchased lines](SOLDI_TRANSACTIONS_CARDS.md); do not reintroduce a posting per line.
- Money calculations use `BigDecimal`; currencies are never summed into one authoritative total.

## People, categories, and tags

- Person selection autocompletes from the existing People/contact database while typing.
- The old Group concept is not part of Soldi v2. Multiple tags replace it.
- Categories are a separate hierarchical-text dimension (for example `Spesa › Supermercato`) and tags remain independent/multiple.

## Recurrences and reminders

- Recurrence is a rule that materializes ordinary transactions when due; it is not a separate posting transaction type.
- Monthly rules support a chosen day or the last Monday-Friday day of the month.
- Editing a future occurrence supports `only this` or `this and following` semantics.
- A reminder may belong to a recurring rule, but a one-off future transaction can also have an independent reminder.

## Attachments and OCR

- The early design retained only attachment references. For captured originals, legacy references and restore limits, use [the current photo storage contract](FINANCE_PHOTOS.md#current-storage-contract) and the bundle verification route. A URI by itself does not prove portable bytes.
- Receipt OCR remains a separate import workflow.
- The cross-currency transfer editor can run on-device OCR on a Revolut screenshot and attempt to fill source/target accounts, amounts, quoted rate, and fee. Users can review/edit the parsed result before saving.

## Screens

The approved screen set is implemented as PersonalHub-native Compose UI:

- Transactions: day grouping, balances by currency, logical transfers, expandable macros.
- Overview: current and projected month-end wealth grouped by currency, plus cash flow.
- Statistics: expense/category summaries per currency.
- Charts: category chart per selected currency.
- Calendar: each day shows that day's wealth in every available currency and marks projected recurrences.
- Accounts, categories, recurrences, add/edit transaction, transfer, recurrence editor, and view options.

Recurring-payment list icons intentionally use locally generated title monograms instead of third-party brand assets.

## Banking refresh: ledger synchronization

Opening Banking or refreshing it reads the existing backend cache and imports eligible booked movements into the local ledger. On servers advertising transaction history, the import also covers older movements already acquired in the archive.
Use the existing account mapping and provider account/transaction identity; preserve manual rows and their associated data.
Only complete, fresh, mapped, unambiguous rows with a valid date and currency are eligible; pending or conflicting rows remain reviewable. The opening balance is not adjusted automatically.
The refresh summary distinguishes downloaded, imported, matched, pending and review rows.
