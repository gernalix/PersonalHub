# PersonalHub deep-link contract v1

PersonalHub exposes stable permalinks for canonical data. These links identify data, not Android screens, activities, fragments, or current UI layout.

## Select the route

- [Public URI forms](#uri-forms) and [stability rules](#stability-rules): identify
  the canonical target; an EDIT hint is navigation, never permission to write.
- [Since When proposals](#since-when-creation-proposals): distinguish public preview
  and in-app confirmation from separately authorized internal creation.
- [Workflowy bridge](#workflowy-bridge): optional, profile-scoped integration;
  node opening is distinct from focus or editing.

When changing a route, verify the [shared URI contract](../contracts/database/src/main/java/com/gernalix/personalhub/contracts/database/HubDeepLinkContract.kt)
and the owning module's navigation, not just Intent delivery.

## URI forms

```text
personalhub://entity/v1/{module}/{entity_kind}/{canonical_id}
personalhub://context/v1/{context_id}
personalhub://event/v1/{event_id}
personalhub://search/v1?from={ISO8601}&to={ISO8601}&module={module}
```

Entity links accept one optional navigation hint:

```text
?action=view
?action=edit
```

`view` is the default. `edit` is non-destructive and may fall back to the normal entity screen when a module has no dedicated edit route. No delete, undo, mutation, token, credential, or other destructive operation is part of v1.

Search timestamps are ISO-8601 offset date-times, for example `2026-09-11T11:15:00+02:00`. `module` may be repeated. Missing `from` or `to` uses the Search screen default for that bound.

## Verified Android App Links

The same read-only entity, context, event, and search routes accept `https://ph.danielegalati.com/{endpoint}/v1/...`. The Android App Links filter verifies that exact host with Digital Asset Links at `https://ph.danielegalati.com/.well-known/assetlinks.json`. The public file contains only the package name and public signing-certificate fingerprint; it serves no PersonalHub data. Keep the existing `personalhub://` permalinks unchanged. The shared `appLink(uri)` helper converts existing read-only routes but is not a default external export: never copy sensitive query values into publicly shared or previewed web links. Since When proposals are excluded from the HTTPS transport. Hosting: Cloudflare Worker `personalhub-app-links` (only the production custom domain `ph.danielegalati.com`; default and preview `workers.dev` URLs disabled). The deployed [`worker.js`](app-links-site/worker.js) returns the public association and generic fallback only, never accesses records or logs request URLs. The certificate fingerprint in the [association](app-links-site/.well-known/assetlinks.json) was read from the installed Pixel package; update both copies only when the authorized distribution signing certificate changes.

## Stability rules

- A canonical ID is the persistent record identity. Renaming an entity must not change its URI.
- Android package names, Activity names, tabs, fragments, and visual state never appear in public permalinks.
- Existing v1 URIs must keep their meaning after UI refactors.
- Missing/deleted entities and contexts produce an explicit unavailable state instead of a crash.
- Unsupported versions and actions fail explicitly.
- Opening a permalink is read-only navigation. Mutation always requires an in-app user action.
- Credentials, tokens, secrets, and private authentication material must never be placed in a permalink.

### Since When creation proposals

`personalhub://since_when/v1/create?source={JSON}` opens a counter proposal for review.
The optional `enabled=true` only preselects the creation control; an external link
never authorizes an automatic database write. The user must confirm inside the app.
Internal opt-in creation uses a separate nonexported host route, and internal
review/creation intents are confined to PersonalHub's package. Source descriptors
can contain personal titles and timestamps and must not be sent to an unrestricted
external intent resolver.

## Workflowy bridge

The Home setting `Integrate Workflowy` is the single feature gate across modules in the active profile and is off by default. When off, Workflowy-specific actions, linked-node affordances, settings, Android share target and Workflowy-days background work are hidden/disabled. Existing Hub Context links remain stored and reappear if the integration is enabled again.

### PersonalHub -> Workflowy

Workflowy node links remain ordinary `HubResourceKinds.WEB_URL` resources connected to canonical PersonalHub entities through Hub Context. One PersonalHub entity may therefore have zero, one or many Workflowy nodes without provider-specific database columns or a Room schema change.

With an API key configured in the Workflowy settings, `+ Workflowy note` creates the note directly through the Workflowy API under the configured `parent_id` (default `today`), receives the stable node id, stores the derived deep link immediately, and optionally opens the created node. The API credential is stored only in app-private no-backup storage encrypted with a non-exportable Android Keystore key; it is not stored in the PersonalHub database, exports, Git data or source code.

`Link existing Workflowy node` remains available for an already-created Workflowy URL and uses the same Hub Context resource representation. No temporary three-digit matching token or later reconciliation pass is required.

### Workflowy -> PersonalHub

When the integration is enabled, PersonalHub exposes an Android `ACTION_SEND` text target. Sharing a Workflowy node link to PersonalHub creates a temporary Hub resource anchor and opens the canonical Hub Context composer, where the user selects the PersonalHub entity/entities to link. Cancelling removes the temporary resource; saving keeps the normal Hub Context relationship. The share component is disabled at Android package-manager level while the global integration gate is off.

### PersonalHub permalinks inside Workflowy

Automatic export adds an optional `profile` query parameter to view links for People, Timer, Places, Finance and Sex. The value identifies the active profile by digest. It prevents accidental cross-profile navigation and grants no permissions. The app checks the exact URI, both opt-ins and the current profile. The `hub/workflowy/home` view opens the local search. Replacing `home` with a local calendar date opens that day. Initiatives and individual visit events have read-only detail views. Encounters open the existing record in their module. The other five kinds use their normal adapters.

The Workflowy menu's `Open synced entry` action is separate from the manual Hub resource menu. A successful export publishes a profile-bound shortcut cache. A changed device credential invalidates it. The app reads V2 once and checkpoints creation, moves and mirror ownership under `workflowy.index.v3.*` in the profile database. If the mapping is absent, exact scoped return links allow recovery even for identical display names. An ambiguous identity stops reconciliation. The original V2 registry stays read-only until separate verification of all previous identities and recovery.

When a V2 export lacks an event permalink, the same profile-scoped `hub/workflowy` view accepts `initiative-` or `visit-` followed by the existing 64-character lowercase export key. This lookup applies only to the enabled projection for the current profile. It must match one record of the specified kind. An unavailable or ambiguous record cannot open. On recovery PH replaces the matching shortcut with the canonical event permalink in the same Workflowy node. Previously issued lookup links still work for the same event.

The reverse permalink remains supported. A Workflowy node can contain a canonical PersonalHub URI.

```text
personalhub://entity/v1/people/person/48
```

PersonalHub resolves the canonical entity through `HubEntityAdapter` and its current `openTarget`, so Workflowy never needs to know which Android screen implements that entity today.

## Examples

```text
personalhub://entity/v1/people/person/48
personalhub://entity/v1/places/place/17
personalhub://entity/v1/timer/session/9821
personalhub://entity/v1/soldi/transaction/771
personalhub://context/v1/391
personalhub://event/v1/88721
personalhub://search/v1?from=2026-09-11T11%3A15%3A00%2B02%3A00&to=2026-09-11T11%3A49%3A00%2B02%3A00&module=people&module=places
```

The same PersonalHub permalink is intended to be reusable from Workflowy, Obsidian, Telegram, Google Calendar, browsers, QR codes, and other external surfaces without adding provider-specific routing logic.


Workflowy integration choices and the downloaded Days index now follow the
canonical profile database and its backup. Feed URL/transport diagnostics and
API credentials remain device-local. Days can be switched off without a local
feed URL; switching off does not erase previously downloaded day links. The
previous standalone day-index file is acquired read-only for Personal and retained.
See BACKUP_PROTECTION.md for restore precedence, inactive
profile limits, ETag invalidation and test evidence.


### Workflowy node-opening contract checked 2026-11-15

The current [Workflowy links documentation](https://community.workflowy.com/t/links-and-backlinks/1676)
(Workflowy documentation account, October30,2026) describes deep links to a specific
bullet and mobile routing to the installed app. The official
[deep-link announcement](https://blog.workflowy.com/deep-links-open-links-directly-in-desktop-and-mobile-apps/)
explains HTTPS App Links on Android and shows the 12-character node URL fragment;
workflowy:// is also documented for native clients, particularly the desktop route.

Current PH source WorkflowyLinkPolicy.deepLink produces an HTTPS workflowy.com/#/
node link from the stable ID. WorkflowyHubBridge.open submits ACTION_VIEW to
com.workflowy.android and falls back to the ordinary URL handler if that explicit
launch fails. No external node is created, removed or opened by this source/contract
review. Existing current URL validation and gate-OFF behavior remain unchanged.

This review is not a physical-client navigation proof. Android routing preferences,
installed-client behavior and exact node visibility must still be observed in the
final Pixel check. Neither referenced contract establishes a guarantee that opening
a node places an editing caret or raises the keyboard. Do not invent focus/query
parameters or desktop/phone synthetic typing as a substitute for supported navigation.
