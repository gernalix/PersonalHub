# PersonalHub alerts

## Unified Alerts

Open **Alerts** from Home to reach the standalone alert center. Its back button returns to the screen that opened it. **All**, **Timer**, **Places**, **Soldi**, **Shipments** and **Substances** show the active profile's upcoming reminders and event rules. Timer completions and the next saved Random time appear alongside Timer rules, and Places shows check-in/out rules. Soldi includes transaction, recurring payment and subscription reminders. Substances includes planned checks and saved Random times. The list reads each module's authoritative state, so Android permissions and inexact delivery can affect when a reminder actually appears as a notification.

**Edit reminder** opens the shipment editor, the matching Soldi movement by transaction UUID, or the Timer session editor. **Manage in module** opens the module for reminders whose specific editor has no route. Create Soldi, Shipments and Substances reminders in those modules. The add button in Alerts creates Timer or Places rules.

## Scheduling and recovery

- `:core:alerts` owns `HubAlertEngine`. `reconcileSlots` reconciles profile-scoped Android identities using a source's existing state. `reconcileTracked` journals identities before arming them and preserves due inexact slots for the receiving Worker to revalidate. `retireTracked` and `cancel` retire owned identities. `reconcileNext` deduplicates eligible occurrences with the source's durable receipts, dispatches due occurrences and arms the next wake-up. The engine uses the existing `HubAlarmPlatform` and `HubNotificationPlatform`.
- Soldi reuses its private alarm journal. Spedizioni reuses its profile's shipment state and delivery receipts. Planned Substances keeps its existing Room notification state, and Random keeps its saved plans. Each domain computes eligibility, renders messages and validates its source again when delivering. Soldi and Substances keep their existing uniquely keyed delivery Workers.
- Planned Substances delivery requires an authoritative, unclaimed profile-local journal row. The existing `sent_at_ms` and `sent_at_utc` fields are durable **attempt** receipts, committed before the Android post (at-most-once, not proof of visibility). Reconciliation preserves a still-valid due alarm while it awaits delivery, explicitly cancels obsolete alarms even after their deadline, and does not re-arm receipts after a clock change. Interaction-end alarms have a 15-minute delivery window; the expiry cutoff does not apply to missed doses or refill reminders. The first eligible interaction-end Worker atomically claims every valid tracked occurrence with the same exact deadline and profile and posts one expandable notification for the cohort. Other Workers for those occurrences cannot post again. A late or invalid member is not included; distinct deadlines remain separate.
- Soldi and Substances use inexact wake-up alarms that Android can deliver during idle. When one fires, delivery requests expedited work on Android 12 and later, with ordinary work as a fallback if expedited quota is exhausted. Android still controls delivery timing.
- `:app` registers the read-only `UnifiedAlertSources` projections and owns the `AlertRuntime` lifecycle entry point. Profile startup and recovery call it directly. One app receiver sends boot, package replacement, time and timezone changes through the existing WorkManager runtime. Profile retirement cancels the outgoing profile's slots while retaining its source settings for restoration. Places remains event-driven and needs no boot scheduling.
- Timer closes an expired session and records any pending completion notice in the same profile transaction. Before requesting delivery it checks the deadline and the session revision, then records the attempt. A stale plan is discarded. A recorded request does not prove the user saw a notification.
- Timer retains its exact and AlarmClock scheduling adapter, existing Random and session identities, and transition and Undo behavior. Delivery receivers remain domain-specific so Android PendingIntents already held by the system keep the same identity and Worker routing across updates.

The shared Android notification platform owns channel creation, posting and cancellation across modules. It also publishes the foreground service notification for the notification archive's continuity mode, which follows Android's service lifecycle. **Notifications** on Home opens the archive of received notifications. **Alerts** manages PersonalHub's own rules and reminders.

Timer rules use Timer tag IDs from the existing snapshot model. Places rules use `place_tags` and `place_tag_cross_ref` in `personalhub.db`. The evaluator checks the domain before matching tags. Places rules live in `alert_rules` and `alert_place_tag_targets`.

## Diagnose reminders that appear together after opening PersonalHub

1. On the exact installed build and active profile, compare the reminder's due time, Android posting time, and when it first became visible. Opening the app is not evidence that it caused delivery. If Android posted before reopening, investigate presentation rather than treating it as a scheduling delay. If posting only follows reopening, check wake-up and worker delivery separately; a reminder already retired from the journal is not proof that no alarm fired.
2. The change in `b9413db2` applies only to Soldi and Substances. The targeted test in `5e452027` checks that one Substances alarm occurrence schedules one expedited job; neither commit proves timing on the Pixel or changes Timer, Shipments, or Places.
3. For physical acceptance, use the authorized Pixel window and the build containing the fix. Set synthetic reminders in each affected module, leave the screen off without opening the app, then verify posting times and check that reopening adds no duplicate for the same occurrence. An earlier v111 observation or a host test does not close this check. Do not copy notification contents into evidence.

## Places triggers

Places alerts are evaluated only after a user-initiated check-in or check-out has been committed successfully.

Supported triggers:

- `PLACE_CHECK_IN`
- `PLACE_CHECK_OUT`
- `PLACE_BOTH`

Supported targets:

- one exact place UUID;
- a set of Places tags matched with `ALL` or `ANY`.

This feature never requests location in the background and is independent from the platform geofence feature already present in Places. Android geofence ENTER/EXIT events do not fire these manual check-in/out alerts.

### Confirming a visit from a geofence

In the private build, **Places geofence notifications** controls detection. The dwell
threshold defaults to five minutes. Android monitors at most 100 fences at once. The
active visit has priority. A moving selection uses nearby places and a boundary for
renewal. Keep precise background location and the notification channel enabled.

Geofences use the active saved places in the current profile. **Automatic visits**
can record a reliable stay with a single match. **Undo** reverses that visit.

When PH has recorded an entry and the location service reports a stay too soon,
PH waits for the configured duration before asking or checking in. The existing
arrival worker requires a fresh position inside the place. An exit, a new entry,
a change of profile or a different active visit invalidates the pending check.
Switching on automatic visits cannot turn a pending question into a check-in.

When several destinations match, **Are you at one of these places?** opens the list
of eligible candidates. History can affect their order. Selecting a place records
the visit at the original detection time. **Add new place** opens a draft at the
detected location. **Save and check in** creates the place and visit together.
Cancelling the draft returns to the candidates. **None of these** declines the set
without creating a visit. The question expires after 30 minutes. Declined candidates
have a 10-minute cooldown. A later visit, incompatible settings or a changed profile
can invalidate an earlier notification.

## Answering a Random Timer

Tap the Random Timer notification or **Answer** to enter minutes in Timer’s result dialog. This opens over the current screen and leaves an unfinished edit in another module intact. Tapping the question title focuses the minutes field. **Save** shows the result. Only **OK** marks the run answered. **Cancel** or Back dismisses it without recording a guess.

An explicit tap targets the original profile, full session ID and deadline, even when a newer session has finished. The app checks the active notification and requires the same completed, unanswered session before opening and again before committing. A dismissed automatic question can still be opened from its active notification. Opening Timer normally still considers only the most recent visible completion. Random alerts with a user-defined message keep their own routing.

## Notification links

After trimming whitespace, if the entire alert message is one supported URI, tapping the notification opens that URI directly.

Allowed schemes:

- `https`
- `http`
- `workflowy`

Workflowy links are explicitly routed to the Workflowy package when it can handle the URI. Unsafe or privileged schemes such as `intent:`, `file:` and `content:` are not auto-opened. If a message contains any additional text, the normal PersonalHub alert destination is used instead.

Android can still show its own app chooser for a generic URL when the user has no default handler. PersonalHub does not add an intermediate confirmation screen.

## Tasker bridge

Every matched Timer alert and every successfully posted Places alert can emit an explicit broadcast to Tasker:

`com.gernalix.personalhub.ALERT_FIRED`

The intent is restricted to package `net.dinglisch.android.taskerm`; unrelated applications cannot receive it as a generic broadcast.

Extras:

- `rule_id`
- `domain`
- `trigger`
- `entity_id`
- `tag_ids`
- `tags`
- `title`
- `message`
- `fired_at_ms`

Tasker is not a dependency of PersonalHub. Without a Tasker profile listening for the action, the broadcast has no effect.

## PH-owned notification operational history

A new additive runtime table in the profile's main database, `notification_history`, is installed by the
existing database open manifest; the Room schema remains 30. The current backup-generation
mechanism covers it. It is not the received-notification archive and does not import content from
other apps. History begins with this implementation; there is no retrospective reconstruction.

- `POST_ATTEMPT` stores the submitted notification title/text, channel, optional module, authoritative
  scheduled timestamp and typed entity reference when supplied, tag/id and UTC epoch-millisecond
  attempt time. A unique emission UUID correlates later events even if tag/id is reused.
- `POST_SUBMITTED` means the Android notify API returned, not that the user saw the notification.
  `POST_BLOCKED` / `POST_FAILED` record known permission/channel/API outcomes without changing delivery
  semantics; `FOREGROUND_SUBMITTED` / `FOREGROUND_FAILED` cover foreground-service calls.
  Cancellation requests have tag/id only and do not claim a user dismissal.
- The existing optional NotificationListenerService can correlate Android POSTED and REMOVED
  callbacks for PH-owned notifications using the emission UUID. A click/dismiss/timeout reason
  is recorded only when Android reports it. Reconnect snapshots are not new deliveries. The
  collector's own persistent status is excluded from callback capture to prevent feedback.
- The platform hook queues detached events on bounded ordered IO, without another service,
  periodic task, or polling. It preserves the originating profile and fails open for actual
  delivery. It never bootstraps the DB ahead of its startup owner. A process death, exhausted
  queue, unavailable DB, or profile replacement can leave
  a gap; failures are reported without notification content in Logcat. Android callback access
  is not necessary for submission history, but is necessary for Android-observed interaction.
- Feature-level decisions that prevent a call to the platform remain domain diagnostics, not
  fabricated post attempts. In-app dialogs are not Android notifications. Missing schedule/entity
  fields are NULL, never guessed from display time or hashed Android IDs. Arbitrary button actions
  cannot be inferred from Android removal; the dedicated geofence diagnostic branch records
  Yes/No and precise prompt outcomes. Integration of domain-specific responses into the central
  correlation is a separate follow-up after that branch lands.

Read only the mounted/exported profile database, e.g.:

```sql
SELECT datetime(occurred_at / 1000, 'unixepoch') AS utc,
       module, event, title, message, emission_id, scheduled_at, detail
FROM notification_history ORDER BY occurred_at DESC, event_id DESC LIMIT 100;
```
