# ZoneKit

Shared Kotlin geofencing for WestfieldParking, FocusBlock and future Android apps.

## Architecture

`:zones-core` is a Kotlin/JVM module without Android dependencies. It owns the zone model, transition state machine, departure classification and in-memory outbox.

`:zones-android` translates Play Services geofence callbacks into core transitions. `ZoneStore.get(context)` owns one `ZoneFileStore` per app-private file. WorkManager delivers pending events in order.

`zones-android/src/jvm` holds the store and the HTTP client without Android, so the desktop app compiles it too.

`:focusblock-shared` holds the FocusBlock screen in Compose Multiplatform. `:focusblock-app` is the Android companion. It stores home locally, fetches the office zone from the server, and provides lunch, resume and manual office controls. `:focusblock-desktop` opens the same screen in a window with the server's status, lunch and resume. A computer does not detect its location and sends no office events. It keeps the server address and token in `~/.local/share/focusblock` on Linux.

The server decides whether a date is an office day. The app sends home exit events with the triggering location's timestamp, rather than the delivery time.

## Core API

- `GeoPoint(lat, lon)` and `Zone(id, name, center, radiusMetres, kind)` describe a circular zone. `kind` is its wire role, such as `home` or `office`.
- `distanceMetres(a, b)` returns the haversine distance in metres.
- `ZoneTransition` contains a zone ID, `Type.ENTER`, `Type.EXIT` or `Type.DWELL`, an `Instant`, and an event ID.
- `ZoneStateMachine.accept` returns whether a transition reaches the local handler. Duplicate ENTER, duplicate EXIT and repeated DWELL are suppressed by default. Set `debounceDwell = false` and `debounceExit = false` to accept newer repeated parking callbacks. Equal or older timestamps do not change presence.
- `ZoneStateMachine.snapshot()` returns a serializable `ZoneSnapshot`. Pass the snapshot to the constructor to restore it.
- `WorkdayDepartureDetector.classify` evaluates an EXIT from its configured zone at `occurredAt`. Its default local window is `[07:00, 09:00)`. Supply a `ZoneId` and an `isWorkday(LocalDate)` predicate that includes public holidays.
- `ZoneEventOutbox` provides `enqueue`, `pending`, `contains` and `markDelivered`. `InMemoryZoneEventOutbox` preserves insertion order and restores pending events and known IDs. `ZoneFileStore` uses it for the production outbox.
- `ZoneEventDto(id, zone, transition, occurredAt)` is serializable JSON. `occurredAt` is epoch milliseconds.

## Android API

`GeofenceRegistrar` checks fine and background location permissions before additions. `register` compares zones and options with a previous `RegistrationConfiguration`. It adds changed IDs before removing deleted IDs. An addition replaces that ID in Play Services without removing unaffected zones. `unregister()` invalidates registration and removes all registrations associated with the library receiver.

`ZoneGeofenceReceiver` processes broadcasts in arrival order. It saves presence and pending events in one update, then awaits durable WorkManager scheduling before finishing the broadcast. Every raw transition enters the enabled webhook outbox independently of local presence debouncing. Historical transitions do not rewind current presence. It uses `triggeringLocation.time` for `occurredAt`. Callbacks without a triggering location are dropped, including for local handlers.

An application can implement `ZoneTransitionHandler.onZoneTransitions` to handle accepted current transitions locally. The receiver calls the handler after persistence. Keep handlers short. Local handling does not require webhook delivery.

Obtain a store through `ZoneStore.get(context)` or `ZoneStore.get(file)`. Both consumers of a canonical file share one owner. Direct construction is internal to the library. `ZoneFileStore.read`, `update`, `record`, `recordManual` and `complete` share one lock. Updates fsync a temporary file beside the state file and atomically rename it over the committed file. `recordManual` updates presence and queues an explicit correction even when presence already agrees.

The store decodes once per process and exposes changes through `states`, a `StateFlow`. Do not assign receivers or workers to another Android process. `ZoneStoreState` includes zone definitions, presence, pending events, credentials and registration options.

Webhook delivery is opt-in through `webhookEnabled`, which defaults to false. The library has no default server URL and does not declare the Internet permission. Webhook consumers must declare that permission and configure their endpoint and token. FocusBlock enables delivery.

Completion history retains the most recent 512 unique completed IDs. Pending events are never pruned by that limit. A completed ID older than the retained history can be queued again, so the server must retain its own replay protection.

`RegistrationWorker.enqueue` registers changed saved zones and options. Unchanged, valid configuration skips Play Services calls. Forced recovery reinstalls desired zones while retaining previous IDs for removal. Boot, package replacement and timezone changes force recovery. After location was switched off and on, recovery relies on the geofencing error callback and on the next app open. Missing permissions persist a permission-required status and keep registration invalid until it succeeds. The companion also forces registration on app resume.

Registration and delivery failures retry after 30 seconds, doubling to a maximum of 5 minutes. Success resets the relevant retry count. New events, connection changes and app resume reset both counts.

`OutboxWorker.enqueue` returns no operation when delivery is disabled, credentials are blank or the queue is empty. New work replaces the unique delivery request. A rejected token uses a 15-minute delay until you save verified credentials or delivery succeeds. Other retry resets retain that authentication delay. Android scheduling and network constraints can delay execution further. `OutboxDrainer` stops when the connection changes, preserving pending events for the new server. Both receivers await their scheduling operations inside `goAsync()`.

`WebhookEmitter.emit` posts a `ZoneEventDto`. A 2xx response acknowledges delivery only with `ok: true`. Only HTTP 400 rejects and removes a zone event. Other non-success statuses, network failures and malformed success responses retain the event for retry. A 401 records `token rejected`. Redirects are not followed. The generic `request` method still returns 4xx refusals for interactive commands.

The library uses platform geofencing. It does not request continuous location updates or start a foreground service. The companion requests one current location when you tap **Set home here**.

## FocusBlock companion

Enter the server's tailnet device URL, such as `http://device.example.ts.net:8080`, and paste the token into **Bearer token**. Choose **Save and connect**. The server URL starts empty. The app verifies `/v1/state` before saving edited credentials or flushing events. That response supplies the office zone and authoritative office-day and phase status.

Allow precise location first, then background location. Choose **Set home here** while at home with location accuracy within 100 metres. Home and office registrations use ENTER and EXIT, with an initial ENTER to establish an inside state after registration. DWELL remains available to other library consumers.

**Start 1h 30m lunch break** requests 90 minutes. The -15m and +15m buttons shorten the lunch to a minimum of 30 minutes and lengthen it back to 90. **End lunch / resume block** resumes the block. Both commands persist the server's full acknowledgement without a follow-up fetch. Manual office controls atomically update local presence and queue enter or exit through the durable outbox.

The status card distinguishes local presence from nullable server office presence. The newest inside home or office occurrence resolves conflicting local presence. An office EXIT does not hide an inside home. Fetches and acknowledgements with status share one persisted server snapshot, ordered by request start within a connection. A delivery receipt without status leaves that snapshot intact. A background delivery to the previous server cannot cancel **Save and connect**; the newest successfully verified save wins.

The snapshot records the observation date in the server's configured timezone. After that date ends, server presence, office day, lunch and phase fields show unknown until a fresh response arrives. Cached office geometry and the departure window remain available. **Refresh** and app resume fetch server state. Local delivery status and the pending count use lifecycle-aware state observation without periodic file reads.

`WorkdayDepartureDetector` drives **Possible office day (awaiting server)** for a pending home departure on the current date. It uses the cached server window and timezone with a weekday estimate, including after an offline cold start. The date refreshes on resume and at local midnight while the screen is active. Without cached configuration, it uses the detector's default window and the device timezone. Malformed windows leave the estimate unknown. The server remains authoritative for holidays, leave and the confirmed office-day flag.

`FocusBlockClient.state`, `lunch`, `resume` and `zoneEvent` return `Success`, `Refused` or `Retryable`. A refusal includes the HTTP status and server `error` text.

## WestfieldParking migration

1. Add `includeBuild("../ZoneKit")` to WestfieldParking's `settings.gradle.kts`. Add `implementation("io.github.brainage04.zonekit:zones-android:0.1.0")` to its app dependencies. The Android library exposes `zones-core` transitively.
2. Convert each parking centre to a `Zone`. Keep its centre ID, name, coordinates and radius. Use a role appropriate to the receiving service.
3. Replace `GeofenceController` with `GeofenceRegistrar`. Save zones and options through `ZoneStore.get(context).update`, then enqueue `RegistrationWorker`. Call `RegistrationWorker.enqueue(context, force = true)` on every app open to restore dropped registrations. Keep `initialTrigger = 0` so reinstallation does not generate synthetic initial events. Populate the store from `rules.centres` at application startup too, so package replacement can restore zones before the first activity opens.
4. Set `webhookEnabled = false` for WestfieldParking. No event enters the outbox and no delivery worker is scheduled. Keep local notification handling through `ZoneTransitionHandler`.
5. Set `transitionTypes` to `setOf(ZoneTransition.Type.DWELL, ZoneTransition.Type.EXIT)`, `initialTrigger = 0` and `loiteringDelayMs = GeofenceRegistrar.DEFAULT_LOITERING_DELAY_MS`.
6. Set `debounceDwell = false` and `debounceExit = false`. Newer repeated callbacks preserve arrival and departure prompts after missed transitions. Keep the application's active-session checks.
7. Replace the platform parsing in `GeofenceReceiver` with the library's manifest receiver. Implement `ZoneTransitionHandler` on the application's `Application` class.
8. Handle DWELL as the arrival prompt and EXIT as the departure prompt. Keep WestfieldParking's subtraction of the loitering delay when it estimates entry time.
9. When auto-detect turns off, clear the stored zones before calling `GeofenceRegistrar.unregister()`. Otherwise, boot registration would restore those zones. Unregistering invalidates registration, so restoring identical zones and enabling detection registers them again.
10. Remove the old geofence receiver declaration. The library forces registration on `MY_PACKAGE_REPLACED`. Trim geofence handling from `SystemEventsReceiver`, keeping its time and timezone cases and any boot, package-replacement or exact-alarm handling needed for reminders.

ZoneKit drops events without a triggering location. WestfieldParking's old receiver did not require one. With both debounce options disabled, newer repeated DWELL and EXIT callbacks reach the local handler. Stale callbacks still do not rewind current presence.

## HTTP contract

Every request includes `Authorization: Bearer <token>`. Request and response bodies use JSON.

- `GET /v1/state` returns `state`, `lunch` and `config`. The app reads `config.office.name`, `latitude`, `longitude` and `radiusMetres`. The response also includes `config.departureWindow.start`, `end` and `timeZone`.
- `POST /v1/lunch` sends `{"minutes":90}` by default and `{"minutes":N}` with N from 30 to 90 in 15-minute steps. The server answers 400 below 30 or above 180 minutes.
- `POST /v1/resume` sends `{}`.
- `POST /v1/zone-events` sends `{"id":"<uuid>","zone":"office","transition":"enter","occurredAt":<epoch milliseconds>}`. The zone is a role string, never coordinates. The FocusBlock server accepts `home` and `office`, with `enter` or `exit`.

`state` includes `phase`, `phaseEnd`, `workEnd`, `reason`, `nextBreakAt`, `overrideAt`, `overrideUntil` and `office`. The office object includes `day` and nullable `inside`. `lunch` includes `taken` and nullable `end`. All epochs are milliseconds.

The server returns 200 for a successful request and an identical event replay. Error bodies include `{"ok":false,"error":"..."}`. A 409 lunch refusal retains that text. Only HTTP 400 removes an invalid queued zone event. HTTP 401, 403, 404, 408, 429, redirects, 5xx and network errors retain it for another attempt.

Delivery is at least once. A process can stop after the server accepts an event and before local acknowledgement. A retry uses the same event ID.

## Privacy

Home coordinates live only in app-private storage on the device. They are not sent to the server or committed to this repo. The wire DTO contains only the role, transition, event ID and timestamp.

The bearer token lives in the same app-private store. The app does not log it. Cloud backup and Android device-to-device transfer exclude app data, including the state file and temporary writes. Cleartext HTTP is permitted only for tailnet device names under `ts.net`. The client rejects the public `ts.net` apex over HTTP, including a trailing dot. Other hosts require HTTPS. The client also accepts HTTP to `127.0.0.1`, the device itself, for tests.

## Known limits

- A persistent retryable error on the first outbox event blocks delivery of later events.
- Android removes geofences when the app is force-stopped. Detection cannot recover while the app remains stopped.
- The server rejects an `occurredAt` more than five minutes in the future with HTTP 400. The app drops that event, including when the device clock is skewed.
- Equal snapshot request-start stamps use the last persisted response.
- `awaitScheduled` has no timeout. A stalled WorkManager scheduling future can hold a broadcast and block the shared receiver queue.
- Forced FocusBlock registration can queue another initial ENTER. The server replays zone history in occurrence order, adding delivery traffic and retained events.

## Build

Use the checked-in Gradle wrapper, JDK 17 and Android SDK 37.1, which Compose Multiplatform 1.13.0 needs. `./gradlew :focusblock-desktop:createDistributable` builds the desktop app and `scripts/install-desktop.sh` puts it in the app menu. The minimum Android version is API 26.

Debug and release builds require the app's own `.signing/focusblock.jks` and `.signing/signing.properties` in the main checkout. The properties file contains `storeFile=focusblock.jks`, `storePassword`, `keyAlias` and `keyPassword`. Both files are gitignored. Worktrees resolve this directory through Git's common directory. `FOCUSBLOCK_SIGNING_DIR` names another one. Missing files fail the signing tasks (`validateSigning*`) with a message naming the file instead of using the host's debug key. Unit tests and compilation need no signing files.

```sh
./gradlew :zones-core:test :zones-android:testDebugUnitTest :focusblock-app:testDebugUnitTest :focusblock-desktop:test :focusblock-app:assembleDebug
```

The APK is `focusblock-app/build/outputs/apk/debug/focusblock-app-debug.apk`.

The JVM tests cover departure-window boundaries, public-holiday injection and DST, actual file persistence, manual corrections, late events, local-only handling, bounded completion history, registration planning, awaited scheduling and fake-server delivery failures. HTTP request assertions run on the test thread.
