# Sesso — encounter registration

## Goal and scope

Native offline module, with Formhaus 0.10.0 (MIT) upstream unmodified. Room
stores individual records in the shared personalhub.db, not an external app's
database or a JSON document. The legacy CSV column names are preserved; no
historical CSV values are committed or imported automatically.

- Wizard source: feature/sesso/src/main/assets/sesso_form.json. Branches:
  anal, oral, manual, group, cruising, substances, partner ejaculation.
- Unchecked applicable checkbox means false; hidden/unanswered details are
  SQL NULL. The adapter enforces this independently of the renderer.
- Start/end use epoch milliseconds, optional rating 1–10. An unchanged
  edited timestamp retains its precise original value.
- People and Luoghi use stable canonical keys with ON DELETE SET NULL.
  Place merge moves encounter references within the existing transaction.
  Timer uses a logical canonical session link; the selector offers the
  most recent 250 sessions plus sessions already linked to an encounter.
- An explicit single draft per active profile is stored in the existing
  hub_preferences namespace sesso.draft.v1. Drafts do not count as encounters.
  Resume checks the original row revision; deleting a draft does not delete
  the original encounter.
- Clickable video/audio/Workflowy URLs require an absolute HTTP(S) or
  Workflowy URI. No attachment download, remote AI or server is required.
- Screenshots are allowed in the list, forms and linked results. Backups follow
  the existing PH database settings; this is not a separate encrypted vault.
  The ordinary local row history and backups retain these writes, including
  draft changes and deleted records.

## Unconfirmed legacy semantics

record, dom and viene_sega remain boolean fields with their historical
labels; sesh_id, orgia_id and cruising_id are optional historical reference
strings until the corresponding legacy target is confirmed. They are not
silently mapped onto unrelated current PH entities. Pain is applicable to any
encounter. Video/audio links are not gated by the ambiguous record flag.
The rating range 1–10 is a proposed product default.

## Scope and remaining work

The module provides list, create/edit/delete, local draft, related selections,
clickable links and the first conditional lubricant statistic. Global Hub
History deep links/backlinks and a dedicated statistics dashboard are separate
extensions; the native database FK and documented logical links already support
external SQL navigation. The module's shortcut does not advertise shared History.
The migration runner prepares a protected database copy; the guarded Pixel
cutover supports 29-to-30 and has host-side mocked tests; device QA and final
release must be validated separately. No NV increment until a
final distributable APK is actually produced.

## Implementation checkpoint (2026-11-27)

Base: PersonalHub main 8f69f5079a8fe7595fc88ce35a0480d8e58eb12d.
Protocol source: MegaVault master 6a9a780b833a1d6bb7be7ddb30ebf45aedd81700.
All verification ran on Fedora, with GitHub Actions disabled.

- [x] Native wizard, draft lifecycle, CRUD and shared Room schema 30.
- [x] Preserve old CSV columns and document ambiguous semantics.
- [x] Update the relationship manifest, guarded migration and rollback.
- [x] `./gradlew :app:compileDebugKotlin`: exit 0 after final source changes.
- [x] Focused Gradle unit tests: SessoFormTest 4, HubModuleTest 3,
  HubActivityPresentationTest 18, PlaceCanonicalMergeTest 2; zero failures.
- [x] Python migration 2, relation catalog 4, guarded cutover 40 tests passed.
- [x] Architecture boundary and Room relation checks passed.
- [x] Independent Formhaus 0.10.0 engine probe: 23 assertions on the final JSON.
- [ ] Verify integration on the canonical branch; the Git commit/remote refs
  are the authority for integration status.
- [ ] Final APK and physical Pixel QA/cutover: separate release step.
  No production DB, phone, NV or historical CSV records changed by this task.

Next release action: follow the existing exact-APK and protected schema 29-to-30
cutover procedure, and check the conditional controls, save/resume/edit/delete
and relational selectors on the physical Pixel before claiming delivery.
