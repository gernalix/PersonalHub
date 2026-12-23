# PersonalHub Privacy Policy

**Effective date:** November 15, 2026

This policy applies to the Google Play distribution of PersonalHub (`com.gernalix.personalhub`). PersonalHub is a personal data and activity-management application. Its core design is local-first: information you enter is stored on your device unless you explicitly configure a feature that sends data elsewhere.

## Data PersonalHub can handle

Depending on the features you use, PersonalHub can store or process information such as:

- people and contact information you enter;
- places, visits, routes and foreground location information;
- timers, sessions, events and reminders;
- substance/intake and stock records;
- WordPulse text-entry/session metrics and, if you grant Health Connect access, sleep context;
- notification contents, message text, sender information and attachment metadata exposed by Android after you enable Notification access;
- finance, transaction and product records, including receipt/order/appointment metadata imported through optional read-only Gmail access;
- photos or files you explicitly attach or import;
- app configuration, backup metadata and synchronization state.

The Google Play build does **not** request background location, call-log access, phone-state access, draw-over-other-apps access, or full-screen-intent permission. Those capabilities are excluded from the Play-distributed build.

## Location

PersonalHub can request approximate or precise foreground location when you use a location-dependent feature and grant the Android permission. The Google Play build does not request `ACCESS_BACKGROUND_LOCATION`.

## Health Connect and sleep context

WordPulse optionally reads sleep sessions from Health Connect to estimate time since waking, recent sleep duration and a personal sleep-duration baseline. It requests read-only sleep access, reads up to 200 sessions within the preceding 30 days, and uses this context on-device for its personal alertness estimate. It does not write Health Connect records or upload the sleep sessions. You can deny or revoke this permission in Android Health Connect settings; typing-based features continue without it. Alertness estimates are personal context, not a medical diagnosis or a basis for treatment decisions.

## Notification archive

Notification collection starts only after you enable PersonalHub in Android Notification access settings. Android may expose notification and message contents, sender information, originating app, timestamps and attachment metadata. PersonalHub stores the archive locally, derives searchable conversations and can associate them with people you select. Attachment contents are not fetched by the collector. Android can redact or omit notifications, so the archive is not a complete message backup.

You can stop future collection by revoking Notification access in Android settings. Revocation does not delete records already archived. The archive remains separate from the main PersonalHub database. Configured complete backups can include the notification archive and its sensitive message contents, using the backup-encryption setting described below.

## Local storage and backups

PersonalHub stores its application database and related state locally on your device. You can export or import the PersonalHub database using the app's backup controls. Android system backup is disabled for the application package; exports are created only through app functionality you invoke or configure. Configured automatic exports use the complete-backup path and can include profile databases, the notification archive, exportable settings and eligible acquired files. References to external files do not guarantee that their contents are included. Complete backups can be encrypted according to the backup-encryption setting; turning that setting off creates future complete backups without encryption and does not rewrite older copies. Encrypted backups require the recovery key to restore. Plain SQLite exports and unencrypted backups are readable by anyone who can access those files; choose and protect the destination accordingly.

## Synchronization and external copies

The current PersonalHub app includes neither Datasette synchronization nor Git Data transport. Its local History and Undo remain local application functions. Export and import use the backup controls you invoke or configure. Another application, such as DriveSync, may transfer files from your chosen backup folder; PersonalHub does not control that application's upload or deletion policy. A folder synchronized by another app can receive unencrypted backups when you explicitly turn backup encryption off. Copies created by older versions in a Git repository or other destination remain subject to that destination's retention and access policies; retiring the integration does not delete those older copies.

## External services

Some user-invoked features can contact external services needed to provide their requested functionality, such as Google mapping/place/address and route lookup, optional Google Play subscription retrieval after Google authorization, or a banking endpoint you configure. Search text, addresses, route endpoints or other request parameters needed for the selected action are sent to the relevant provider. Google authorization can be revoked through your Google account. Imported subscription or bank archives and locally retained results remain until you delete them. Requests may necessarily expose ordinary network metadata such as your IP address to the service provider. These services do not receive the app's complete local database through the current PersonalHub app.

Places first checks the Copenhagen address and public place files on your device. If there is no local match, the device’s Android geocoding service may receive the typed search and a fixed Copenhagen area. That service can use the network. You can separately enable Google Places for unmatched searches. If it times out or fails, Android geocoding can still provide results. This search does not request your current location.

Automatic catalog updates are off by default. Enabling them allows background requests for city and registry data from BBBike, the Danish food authority and the City of Copenhagen. These services receive normal connection details such as your IP address. The requests contain no search text, saved places, visit history or device location. Disabling updates keeps the latest local copy.

When private-build background place recognition is enabled and permitted, nearby public destinations can take part in geofence detection. A reliable stay at a single destination can save its details, tags and a visit in the active profile. If several places match, the notification lets you choose a place, add one or decline. You can disable nearby public place recognition independently of catalog updates.

Google Places SDK can also send device and SDK information, IP address, diagnostic/crash data and an app-specific Maps Platform identifier to Google when its services are used. Depending on the request, search inputs, geographic bounds and location coordinates can be included. Google processes this information under its own privacy practices. See [Google Places SDK data disclosure](https://developers.google.com/maps/documentation/places/android-sdk/play-data-disclosure) and [Google Privacy Policy](https://policies.google.com/privacy). This SDK processing must be considered separately from PersonalHub’s local storage.

ML Kit is used for on-device receipt and PDF text recognition. Its Android SDK can send device/app information, installation identifiers, processing configuration, event/error codes and performance measurements to Google for SDK diagnostics and usage analysis. This operational data is distinct from uploading the receipt image or recognized text. See [ML Kit data disclosure](https://developers.google.com/ml-kit/android-data-disclosure).

## Gmail and manual sharing

If you authorize Gmail, PersonalHub uses read-only access to find receipts, orders and appointment invitations and, when requested, read selected attachments with on-device OCR. You choose the history range and whether to enable daily background refresh. Useful metadata and source references are retained locally; email bodies, downloaded attachments, Google access tokens and AI reply text are not retained as part of this receipt catalog. Google Identity manages the authorization session; you can revoke it in your Google account. Revocation does not delete metadata already imported or exported.

Google API data is used for these requested user-facing features, not advertising, sale or developer AI-model training. PersonalHub’s use and transfer of Google API information follows the [Google API Services User Data Policy](https://developers.google.com/terms/api-services-user-data-policy), including its Limited Use requirements.

Optional AI assistance uses Android’s share chooser. When you choose a destination such as ChatGPT and send the prepared receipt or email text, that selected content leaves PersonalHub and is handled under the recipient’s data and retention policies. PersonalHub makes no automatic AI requests. Review the prepared content and the recipient before sharing sensitive records; returned suggestions require your review before being saved.

## Advertising, sale of data and developer analytics

PersonalHub is not designed to sell personal information. The current Google Play build does not include an advertising SDK or a developer-operated behavioral analytics backend.

## Permissions

PersonalHub requests Android permissions only for features that need them. Permission availability does not itself cause a feature to collect data; Android permission prompts and in-app actions control access. The Play build intentionally excludes permissions with elevated Google Play policy requirements when they are not required for its core store-distributed functionality.

## Security

PersonalHub uses Android application sandboxing for local data and HTTPS for network features that you explicitly configure or invoke. No software or storage method can guarantee absolute security; keep your device and any configured repository appropriately secured.

## Retention and deletion

Local PersonalHub data remains on your device until you delete it through app/device controls, replace it through an import, clear the application's storage, or uninstall the app. Data copied to an export file remains until you delete that file. Data copied to a configured Git repository remains according to that repository's policy and configuration.

PersonalHub does not provide a developer-hosted account system in the Google Play build, so there is no separate PersonalHub cloud account to delete.

Revoking a permission or external-service authorization stops future access; it does not remove previously stored local records, exports or remote copies. To remove all app-local records, including the notification archive, clear PersonalHub storage or uninstall it after preserving any information you want to keep. This does not delete source records held by Health Connect, banks or Google, or copies in your chosen backup folder or Git repository.

## Children

PersonalHub is a general personal-organization application and is not specifically directed to children.

## Changes to this policy

This policy may be updated when PersonalHub's data handling or distributed feature set changes. The current version is published with the application's source repository.

## Contact

For privacy questions or requests concerning PersonalHub, use the project's issue tracker when you have repository access:

https://github.com/gernalix/PersonalHub/issues
