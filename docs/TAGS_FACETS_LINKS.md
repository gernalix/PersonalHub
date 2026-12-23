# PersonalHub tags, facets and cross-module links

## Read by task

| If changing… | Read | Preserve |
| --- | --- | --- |
| Repeated field, result list or tag chip | [Linked values in records](#linked-values-in-records) | Count distinct records and preserve the original type, scope and identity. |
| Entity, tag or filter meaning | [Core semantic rule](#core-semantic-rule), [saved filters](#search-and-saved-filters) | A facet is not a storage type; a saved query is not a new tag. |
| Timer vocabulary or legacy migration | [Timer namespaces](#timer-mandatory-separation-of-tag-sets), [migration](#migration-of-existing-module-tags) | Now, Events and Since When keep independent references and names. |
| Picker or backlinks | [Compatible facets](#facets-and-universal-picker), [links and backlinks](#generic-cross-module-links-and-backlinks) | Keep structured fields; store one link and open the original entity. |
| A tag edit from History | [Scoped edit evidence](#history-edit-checkpoint-2026-11-14), [acceptance direction](#acceptance-direction) | Preserve identity, aliases and assignments; do not infer rollout from one QA checkpoint. |

## Scope

This is the canonical product/architecture specification for tags/facets across **People, Timer, Places, Substances and Soldi**. WordPulse and Salute are explicitly out of scope for the tag UI/engine.

The existing Hub Context system is the foundation for facets, cross-module entity selection and bidirectional links. Do not replace it with a competing graph system.

## Core semantic rule

Keep these concepts distinct:

- **Entity**: something with identity and its own attributes, e.g. a Person, Place, Substance or Account.
- **Event/record**: something that happened at a particular time and is not a reusable label, e.g. a Soldi transaction, Timer session, Substance intake.
- **Tag**: free classification/context that can be attached to entities/records.
- **Facet**: the common UI/search representation of anything that can be selected or used as a filter. A facet can represent an Entity or a Tag without changing its underlying data type.

Never convert People, Places, Substances, transactions or Timer sessions into tags merely to simplify UI.

Examples:

- `👤 Ahsan` -> Person entity exposed as a facet.
- `📍 Copenhagen` -> Place entity exposed as a facet.
- `💊 Meth` -> Substance entity exposed as a facet.
- `🏷 holiday` -> actual tag exposed as a facet.
- a specific 87.50 DKK transaction remains an event/record, never a tag.

## Linked values in records

A tap on a meaningful recurring field opens the matching records from the active
profile across all dates. The threshold is two distinct records including the
current one. Several fields pointing to the same entity on one record count once.
Refresh the selection after edits, removals and resume. Present ordinary values
as text and linked values with a thin underline and the theme accent. Group the
small role icon with its value. Wrap between complete values. Only a value wider
than the available row uses an ellipsis. Keep secondary fields in Details. A
linked personal tag is a rounded chip with a single leading `#`. Keep internal
selection terminology out of the app.

`HubValueBuilder` builds an in-memory projection. The key of a scalar contains its
field, definition or scope and normalized value. An entity key uses the original
module, kind and canonical ID. Follow only real stored links between modules.
Group results by their destination module. The two counter modes share canonical
counter identities and have separate result groups. History retains its own
cursor, editor, details and Undo. The notification archive retains its independent
storage and paging. The selection writes no links, keywords or tag definitions.

The revised B results use bordered cards. Each module has a tinted header,
its own icon, a count and an expand or collapse button covering the full header.
All groups start open. A pinned header remains available while its rows scroll.
Closing one group leaves the other groups and their original tap targets intact.
A data refresh retains the choice for that value. A different value starts open.
Keep rows lazy. Finance has separate controls for transactions, purchased products
and bank movements. Linked History marks its loaded count with `+` while
another page is available. The ordinary History timeline keeps its own layout.

### Selective preview A

| View | Eligible fields and boundaries |
| --- | --- |
| People | Company, nationality, age, both interpretable addresses and useful values of a universal definition. Street and building include city. Residence and nationality are separate. Omit phone numbers, handles, personal identifiers and provenance. |
| Places | Street, neighbourhood, city, country and reliably attributed types and brands. Keep individual place identities. Exclude visits and travel, aliases, display names, radius and geofence parameters. |
| Timer | Activity, event template, event macro, eligible values under their own field definitions and linked people or places. Since When and Countdown only group shared sources. Omit units, display options, Chains and Alerts. |
| Substances | Substance, intakes, stock changes, prescription, type, prescriber, as-needed use, macro and involved substances. Compare a dose only for the same substance and unit. |
| Sex | Linked partner and place, practices, roles, group, cruising, substances, protection, initiative, enjoyment, ratings, kink, pain, ejaculation, lubricant and media presence. An explicit negative answer has its own meaning. Omit unknowns. |
| Shipments | Carrier, pickup point, status and shared order ID. The shop is the collection point. Sender email is for mail recognition. Neither establishes the seller. |
| Notifications | App, sender identity, conversation, group, readable channel, explicitly mapped person, PH reminder module and destination. [Recurring text](NOTIFICATIONS.md#recurring-text) is a separate text match. |
| History | Module, affected entity and operation, with independent full-history queries. |
| Finance | [Transactions, products, Cards and original banking records](SOLDI_TRANSACTIONS_CARDS.md#navigazione-per-valore-ricorrente). |

### Expanded preview B

Both previews use the same presentation and two-record threshold. The table
below lists the extra choices to review. Acceptance is per module. A literal
text search leaves canonical identities and existing relationships intact.

| View | Additional fields in B |
| --- | --- |
| People | [First name and last name](PEOPLE_CUSTOM_FIELDS.md#nome-e-cognome) as two separate values, nickname, birth year, phone and international prefix, email and web domains, web resources, platform, verification, initiative, field source and field definition. |
| Places | Place name and alias text, building, postal code, municipality, region, district, category, operator, radius, source and geofence actions. Visit fields include the place, event, duration and recording method. A linked Timer session keeps its own ID, people and tags. Saved route estimates and check-in results stay separate from actual visits. |
| Timer | Duration, planned duration, state, start and end times, resource, domain, event name, field definition and type, text, choice, number and Boolean values. Chains include the activity, position, resource and domain. Only an explicit active run associates its step with a session. Alerts include trigger, match, scope, status, delivery, frequency and cooldown. |
| Since When and Countdown | Title, units, count mode, colour, source type and the original source. |
| Substances | Total intake dose for the same substance and unit, dose and stock units, schedules, frequency, treatment and state. Prescriptions include pack and renewal details. Interaction rules keep target, before and after intervals and mode separate. |
| Sex | Additional explicit answers, presence of a Workflowy link, timing and repeated source references. Leave missing answers blank. A cross-module result opens the specific encounter using its original profile. |
| Shipments | [Parcel detail and history](SHIPMENTS_V1.md#dettaglio-della-spedizione), order email rule, carrier domain, delivery and pickup dates, reminders and event source. |
| Notifications | Category, profile, event, removal cause, group or individual, attachment type, sender reliability and completeness. PH reminders keep channel, event, title, recipient type, time and delay. |
| History | Entity type, source, actor, changed field, typed previous or new value, operation group, version, status and undo information when recorded. Paginate on the original journal groups. |
| Finance | Purchased quantity and time. Amounts, prices and balances stay plain. |

A resource explicitly shared in Hub Context uses its saved entity reference.
Two resources with the same title remain distinct. Multiple contexts joining
the same two records count once. Include participants that share the resource.
Keep the separate Open action for the original document or note, and keep
Workflowy in its dedicated controls.

Quick buttons and event groups in Events keep their compact action layout.
Tap the title to record an event or supply required fields. Hold it to customize.
The overflow menu contains the original tags and, for repeated templates or
macros, **Related events**. Saved entries retain direct links in the history.

In Substances, the clock marks a timed interaction window. Include before
or after in the visible duration. A matching duration on the other side of a
dose is a different field. Keep dose, stock and time units separate. Give
module-specific captions distinct resource names because the app merges the
feature resources into one table.

On dated records, B adds day, weekday, ISO week, month, year, time of day,
weekend and gaps between consecutive records of the same kind. A calendar
day spans local midnight to the next local midnight. Follow all provider pages
and group records by module. Count starts on that day. Products follow their
transaction and never make an isolated transaction qualify by themselves.
Keep delivery, pickup and prescription dates in their own fields. An external
notification summary in shared results shows its app and time. Open the
archive record to read the content.

WordPulse has no linked-field rollout. Its input filter discards unsupported
characters without a dialog. [The synthetic gallery](ANDROID_JOURNEYS.md#prova-interattiva-dei-valori-ricorrenti)
is separate from a release build.

## One shared tag engine, not one forced vocabulary

Implement one reusable PersonalHub tag engine and shared UI components. Tags are **namespaced/scoped** by default so module vocabularies do not pollute each other.

Required tag namespaces:

- `people`
- `places`
- `soldi`
- `substances`
- `timer.now`
- `timer.events`
- `timer.since_when`

Also support an optional explicit **global/cross-module** scope for tags intentionally shared between multiple modules. A local picker shows its own namespace plus explicitly global compatible tags; it must not show unrelated module-local tags.

The engine and UI are shared; the vocabulary is not.

## Timer: mandatory separation of tag sets

The legacy design shared definitions between Timer Now, Events and Since When. The requirements below describe their separation; verify the bridge, references and migration evidence before claiming any profile is fully migrated.

After migration:

- Now/Timeline/session/task/time-fence/session-chain behavior uses only `timer.now` tags.
- Events/templates/entries/macros use only `timer.events` tags.
- Since When/life periods use only `timer.since_when` tags.
- Creating, renaming, archiving, deleting or merging a tag in one namespace must not mutate a same-named tag in another namespace.
- If Timer keeps a Tags management screen, it must expose three explicit tabs/sections: **Now | Events | Since when**, each backed by its independent namespace.

Migration of legacy Timer tags must be lossless and deterministic:

1. inspect real references;
2. if a legacy tag is referenced by one surface, migrate it to that surface's namespace;
3. if it is referenced by multiple surfaces, create independent copies in each relevant namespace and remap each surface's references;
4. a legacy tag with no references defaults to `timer.now` so it remains visible/manageable without creating unnecessary copies;
5. preserve applicable metadata/history and do not silently merge same-named tags across namespaces.

## Shared tag data model

Use a normalized common model integrated with the single `personalhub.db`. Exact names may adapt to existing Room conventions, but the model must support:

### Tag definition

- stable id
- namespace/scope
- display name
- normalized name
- optional description
- optional icon/emoji
- optional color
- created/updated timestamps
- archived state
- pinned/favorite state
- optional global/cross-module scope
- module-specific metadata only where genuinely necessary; avoid duplicating the whole engine

Uniqueness is by namespace + normalized name, not globally across every local namespace.

### Tag aliases

Support aliases resolving to one canonical tag, e.g. `CPH` and `København` -> `Copenhagen`.

### Tag assignments

Assignments must support:

- canonical target via Hub entity binding/ref rather than ad-hoc comma-separated text
- tag id
- timestamp
- provenance: `manual`, `suggested` or `automatic`

Suggestions should require user confirmation by default. Do not silently auto-tag existing records unless a narrowly defined rule explicitly says so.

### Optional tag hierarchy

Retain/support parent relationships where useful, but do not force hierarchical browsing on every module. Detect/prevent cycles.

## Migration of existing module tags

Migrate existing data rather than layering another duplicate implementation:

- People: migrate existing `tags` / `contact_tags`.
- Places: migrate existing `place_tags` / `place_tag_cross_ref`.

Places derives search tags locally from each name, brand, category and subtype. The catalog
shows proposals without adding thousands of shared tag rows. On save, automatic arrival
or reconciliation of existing places (including imports and archived records), the feature
uses the Places namespace and `AUTOMATIC` provenance. A name shared by several branches
can suggest common tags without guessing the branch or its coordinates. Generated tag names
are user data, including Italian category labels. A per-place record of considered proposals
keeps manual removals, archived tags and renames from being reversed on the next scan.
- Soldi: migrate existing `finance_tags`, transaction/recurrence tag refs and fix the current transaction-editor behavior so selected tags are actually persisted.
- Timer: migrate as described above.
- Substances: introduce tags through the common engine; keep Substance identity/dose/route/timestamps as structured data, not tags.

After migration there must not be multiple live tag engines that can diverge.

## Facets and universal picker

Extend the existing Hub Context adapter/runtime instead of inventing a parallel graph.

Provide one reusable semantic/facet picker that can search compatible adapters and tags from a single field.

Example:

```
Search people, places, substances, tags...
ahs
  👤 Ahsan
cope
  📍 Copenhagen
  🏷 Copenhagen-trip
```

Selected context is displayed as typed chips, for example:

```
[👤 Ahsan] [📍 Netto Nørrebro] [🏷 holiday]
```

The picker must:

- search across compatible entity adapters and tag adapters;
- group/label results by type without requiring permanent separate selectors;
- support autocomplete;
- allow creation of a tag inline when permitted;
- support recent, pinned and frequently used suggestions;
- support contextual/co-occurrence suggestions;
- keep underlying entity identity intact;
- accept `#foo` as a tag-focused shortcut, while normal text searches all compatible facets;
- allow module/type filters when useful;
- avoid showing unrelated namespace-local tags.

Where a structured field is semantically required (e.g. Soldi account, amount, category), keep it structured. The universal picker replaces optional contextual selectors, not required business fields.

## Generic cross-module links and backlinks

Use Hub Context / HubEntityBinding as the common link layer.

A link is stored once and rendered bidirectionally. Do not create duplicate copies of source records.

Example Soldi transaction:

```
Netto · 87.50 DKK · 2026-09-22 18:43
Context:
[👤 Ahsan] [📍 Netto Nørrebro] [🏷 holiday] [🏷 shared]
```

It must appear as a backlink from:

- People -> Ahsan -> Related -> Soldi
- Places -> Netto Nørrebro -> Related -> Soldi
- Tags -> holiday -> Related -> Soldi
- Tags -> shared -> Related -> Soldi

Tapping a backlink opens the original Soldi transaction.

Support many-to-many links (e.g. multiple people). Preserve meaningful relation roles when available (e.g. participant, occurred_at, merchant_place) even when the UI is a single compact picker.

## Shared Related/backlink UI

Provide reusable components for linked items and groups. The same transaction card can render under People, Places or Tags while hiding the facet that is redundant in the current context.

Related sections should expose counts by module/entity kind and remain configurable through the existing Hub-related preferences.

## Global tag browser

Provide a PH-level Tags entry/browser covering the five in-scope modules.

For a tag show:

- usage count
- usage by module/entity kind
- recent linked items
- rename/edit/archive/delete controls when allowed
- aliases
- merge
- pinned state
- description/icon/color if set

Tapping a tag opens all linked records/entities across compatible modules.

## Common tag operations

Implement once and reuse everywhere:

- add/remove multiple tags
- inline tag creation
- autocomplete
- chip rendering
- search/filter by tag
- AND filters
- OR filters
- NOT/exclusion filters
- "No tags" / untagged filter
- recent tags
- most-used tags
- sort by frequency
- sort by last use
- usage counts
- rename
- archive/unarchive
- delete with safe referential behavior
- restore where supported
- merge duplicate tags
- duplicate/near-duplicate warning before creation
- alias management
- pin/favorite
- bulk add/remove tags
- copy tags from another compatible entity/record
- undo through the existing Hub activity/audit machinery
- compact chip overflow (`tag1 tag2 +N`) on small cards

## Search and saved filters

Integrate facets/tags into module search and PH/global search.

Support combinations such as:

- `#holiday`
- person Ahsan + tag holiday
- place Copenhagen + tag restaurant
- AND / OR / NOT combinations

Saved combinations are **saved filters/queries**, not new tags. Keep them distinct from tag definitions.

## Module-specific behavior

### People

- module-local tags remain useful for relationship/context classification;
- facet picker/backlinks allow People entries to participate anywhere without converting people into tags;
- bulk tagging;
- tag filters/search;
- related cross-module items on person detail.

### Places

- tag filters in list and map;
- show/hide map groups by tag;
- multi-tag filtering;
- `favorite`, `to-visit`, `quiet`, etc. remain personal tags, distinct from structured Place identity/category;
- marker styling may derive from a chosen tag/icon/color without hard-coding category duplication;
- bulk tagging;
- related cross-module items on place detail.

### Timer

- three independent tag namespaces as above;
- Now/Timeline analytics aggregate duration by `timer.now` tags;
- compare tag durations and filter timeline by tags;
- preserve timed-tag/time-fence metadata only in `timer.now` where semantically applicable;
- Events use `timer.events` tags for templates/entries/macros and event search;
- Since When uses `timer.since_when` tags for life periods;
- quick-start and tag ranking must use only the relevant namespace.

### Substances

Keep substance, dose, route, timestamp and prescription relationships structured. Tags provide optional context such as `alone`, `party`, `sleep`, etc.

Support tag filtering and descriptive aggregation by tag. Do not infer medical conclusions from the tag system.

### Soldi

Category answers "what kind of expense was this"; tags answer "in what other contexts do I want to find it".

- remove/fix the current non-persisting tag field by wiring it to the common engine;
- retain account/category/person/place as structured concepts where appropriate;
- use the universal context/facet picker for optional Person/Place/Tag/Substance links rather than one always-visible selector per module;
- search must include tags/facets;
- photo-only results remain compatible with facet/tag filtering;
- aggregate spending by tag and period;
- recurrence tag behavior migrates to the common engine without data loss.

## Smart suggestions

Suggestions may use:

- recently used tags
- frequency
- prefix match
- tags commonly used together
- existing linked facets/context

Default behavior is suggestion, not silent assignment.

## Maintenance/statistics

Provide a tag-maintenance view or functions for:

- most used
- recently created/used
- unused
- used once
- archived
- possible duplicates
- aliases
- merge candidates

## Import/export and integrity

The common tag/facet/link tables are part of the single PersonalHub database authority and therefore of canonical backup/export/import.

Never serialize assignments as a comma-separated tag string.

Preserve foreign-key integrity. Migration must be crash-safe under the existing database migration/rollback system.

## UI principles

- One compact semantic picker is preferred over several permanently visible optional selectors.
- Use role icons for typed values and rounded chips for personal tags.
- Keep required structured fields separate.
- Do not expose internal IDs.
- Keep the account and personal tags visible in the purchase summary. Collapse secondary metadata.
- Long-press/menu may expose rename/remove/edit when appropriate.
- Reuse the shared field, tag and result components in all participating modules.

## Acceptance direction

The implementation is complete only when:

1. one shared tag engine serves all five in-scope modules;
2. legacy tag data is migrated losslessly;
3. Timer Now / Events / Since When tag vocabularies are independent;
4. the universal facet picker can select entities and tags without converting entities into tags;
5. cross-module links/backlinks work in both directions;
6. Soldi tag selection persists;
7. module-specific filtering/analytics described above work;
8. common maintenance features (rename/archive/merge/aliases/pinned/bulk/untagged/search) are available through shared code;
9. WordPulse and Salute remain unaffected by the new tag UI/engine;
10. Room migration, architecture boundaries, unit tests, emulator/device persistence and deep-link/backlink navigation pass without data loss.

## History edit checkpoint (2026-11-14)

Tag EDIT links now open the existing owner form with name/details in one atomic
`SharedTagEngine.editTag` operation. Duplicate/stale/missing/no-op handling preserves
identity, scope/kind, current usage metadata, assignments and aliases. The editor reads
the requested tag by key rather than first loading the browser's entire collection.
Opaque identities are encoded only in the URI segment; reserved characters do not
justify changing stored identities. VIEW and separate Rename remain available.

Actual evidence and limits are in [HISTORY_EDITOR_BEHAVIOR.md](HISTORY_EDITOR_BEHAVIOR.md):
JVM1589:5 and1594:1; Android1592/1595 on isolated QA83 emulator, including real History
body taps, repeated opening, rejected duplicate and saved metadata with relations intact.
The later domain suite1596:6 includes exact preservation of unchanged legacy blank/raw
fields; that leaf has compile/unit proof after the preceding UI APK, not a new delivered APK.
This bounded checkpoint does not certify every acceptance item above, every entity type,
rotation/Activity path, global Undo, live migration or final device delivery.
