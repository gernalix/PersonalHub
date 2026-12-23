# Play declarations — evidence and proposed answers

Prepared 2026-11-11; handling and publication obstacles refreshed 2026-11-15 for the Play variant. These are preparation notes, not proof that Play Console has accepted any declaration. Submit only for the exact tested signed bundle. Recheck SDK versions and configuration at release time. See [current publication obstacles](PLAY_STORE_RELEASE.md#publication-obstacles--verified-november-15-2026), including the private/404 privacy URL and unresolved health/account eligibility.

## App content

- Ads: no advertising SDK or ad display is included in the current build.
- Access: the local core needs no PersonalHub account. Explain optional Android permissions; do not give reviewers personal accounts, private bank credentials or live archives. External bank/Google features need user-owned configuration or authorization. Git Data transport has been retired; historical copies are a separate preservation concern.
- Financial features: complete the declaration even for personal bookkeeping. The proposed current category is “Other”, describing local account/transaction records and optional read-only bank reconciliation. Do not claim the app has no financial features. No lending, payment execution or money transfer is implemented; select only the categories supported by the actual Console questionnaire and app behavior.
- Health: include user-entered intake/stock/reminder records as well as WordPulse personal sleep/alertness context. The store descriptions explicitly state the non-medical purpose and remind users to consult a qualified healthcare professional. Declare optional Health Connect READ_SLEEP for WordPulse sleep and personal alertness context. Request no write or unrelated health permissions. The in-app rationale links to the same privacy policy as the listing. Estimates are not diagnostic or treatment tools.
- Notification archive: demonstrate the disclosure, Cancel and Continue actions, Android permission screen, and revocation. Explain capture while the app is closed and the optional exported archive.
- Audience: personal organization with finance and substance/intake records is intended for adults; use an adult target audience. Complete the content-rating questionnaire based on actual app content, including the substance feature; do not infer an IARC rating from the target audience.
- Foreground precise location: retain only for user-requested place/check-in actions. Check whether the precise-location declaration is required in the account and follow the Android 17 location-button deadline in PLAY_STORE_RELEASE.md.

## Data safety inventory

Do not answer “no data collected” just because the main database is local. Places SDK and configured network features must be included. Play defines collection as off-device transmission, with specific exceptions for user-directed transfers and ephemeral handling. Verify the actual Console wording before submission.

| Data / feature | Observed handling | Declaration preparation |
| --- | --- | --- |
| Optional public catalog updates | Fixed city and registry downloads over HTTPS from BBBike, Fødevarestyrelsen and the City of Copenhagen expose ordinary network metadata such as IP. No user query, coordinates or profile data in the requests. | Off by default. Reassess endpoint and data handling before Play distribution. Background recognition is confined to the private build. |
| Places lookup | Copenhagen catalog matches stay local. The Android geocoder may send unmatched queries and a fixed region to a network service. Optional Google lookup sends search text and geographic bias, SDK/device metadata, diagnostics, IP and SDK identifier per Google disclosure. | Account for app functionality plus Google service diagnostics/analytics; device or other identifiers and diagnostics. Assess approximate/precise location and search-history categories from actual invoked requests. Do not mark all SDK data ephemeral without provider evidence. |
| Receipt OCR SDK | Bundled ML Kit text recognition 16.0.1; image/text recognition on-device, SDK operational metadata and installation IDs per Google disclosure | Include diagnostics, device/other identifiers and usage-related data as applicable. On-device OCR does not imply that SDK operational telemetry is absent. |
| Gmail receipt import | Optional gmail.readonly authorization; selectable history and optional daily refresh; local catalog metadata | Describe email/message data access and background refresh. Complete Google OAuth verification for the restricted scope and register the production app-signing certificate before claiming public Gmail availability. Imported catalogs follow main DB backup rules. |
| Manual AI sharing | User sends prepared receipt/email text through Android’s chooser; no automatic AI API requests | Explain destination and user-directed transfer; do not claim selected text remains on-device after sharing. |
| Foreground location | Optional Android permission; location context can bias Places search and support requested routes | Declare the location categories transmitted by the enabled network use cases; local-only coordinates alone are not off-device collection. |
| Health Connect sleep | Read-only, preceding 30 days, at most 200 sessions; context processed on-device | Health declaration required even if sleep records are not collected off-device. No Health Connect session upload is implemented. |
| Notification/message archive | Locally stored text, sender and attachment metadata; optional configured folder exports | Explain sensitive contents and background capture in privacy/disclosure. Determine transfer exceptions from the chosen provider/destination, not from the fact that an export began on-device. No Git Data export of this archive. |
| Finance/subscriptions | Local user records/imports; optional user-configured bank endpoint and Google Data Portability authorization | Include actual service-bound request data. Imported local records do not by themselves mean developer collection. Never upload personal samples for review. |
| Complete backup: database, notification archive, settings and eligible acquired files | Manual/automatic local exports to a user-selected directory; optional transfer by separately configured DriveSync. Encryption switch can be changed at any time: new exports follow the selected state; existing copies are retained. Linked external files are not automatically proof of included bytes. Current code is not proof of live DriveSync configuration or full device restore. | Document destination, automatic configuration and actual transfer exception. Distinguish PH's local export from DriveSync upload. Explicit encryption-off permits plaintext exports even in a synced directory; no silent plaintext fallback on encryption errors. Verify exact bundle contents and recovery separately. |
| Historical Git copies | Retired Android Git Data transport does not delete remote repository history or prior exported files | Preserve recovery evidence and inventory separately. Do not describe these as current app uploads or claim that retiring workers deleted remote data. |

Distinguish transport encryption from backup encryption. Do not claim every network transfer or exported file is encrypted: configurable endpoints require verification and the backup switch explicitly permits plaintext. Do not claim remote data deletion on a local clear-data/uninstall: exported files, historical repository copies and provider-held data remain separate.

## Sources

- [Financial features declaration](https://support.google.com/googleplay/android-developer/answer/13849271)
- [Health content and services](https://support.google.com/googleplay/android-developer/answer/16679511)
- [Google User Data policy](https://support.google.com/googleplay/android-developer/answer/10144311)
- [Prominent disclosure and consent](https://support.google.com/googleplay/android-developer/answer/11150561)
- [Health Connect publication](https://developer.android.com/health-and-fitness/health-connect/publish)
- [ML Kit data disclosure](https://developers.google.com/ml-kit/android-data-disclosure)
- [Google API Services User Data Policy](https://developers.google.com/terms/api-services-user-data-policy)
- [Places SDK data disclosure](https://developers.google.com/maps/documentation/places/android-sdk/play-data-disclosure)

## Evidence still required

Google OAuth verification / production Android-client registration for Gmail and Data Portability, Console acceptance of declarations, content rating, app-signing certificate continuity and any account-specific testing/verification prerequisites remain unverified. The store text lives in `fastlane/metadata/android/{en-US,it-IT}`. Screenshots must come from the tested Play variant with synthetic data, never a personal device archive.
