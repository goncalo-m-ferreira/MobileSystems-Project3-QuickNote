# Android location data

## API models and validation

The backend includes `location: null` for notes without a location. A located note contains numeric `latitude` and `longitude` and a string or null `address`. `ApiNote` retains the raw location JSON so its wire types and presence can be checked before mapping. `NoteLocation` validates finite coordinates in the inclusive ranges −90 to 90 and −180 to 180. Zero is valid. An address is optional and its original text is retained. The validator uses the same whitespace set as migration 002 and rejects empty or whitespace-only addresses, NUL, unpaired surrogates and strings over 500 Unicode code points. A supplementary character counts once.

A valid location object replaces cached coordinates and address. A valid coordinate-only object clears the cached address. An explicit JSON null clears all three fields. An absent field or malformed location leaves the matching cached location in place. If there is no cached location for that note, its local location fields stay null. Numeric strings, incomplete pairs, invalid addresses and non-finite numbers are malformed. These rules allow valid note text and metadata to sync while keeping the last known location available offline.

## Request bodies

`NoteRequest(title, content)` defaults to `NoteLocationChange.Unchanged`. Both Retrofit's default Gson converter and the editor's manual Gson encoding use the same request-scoped adapter. The adapter enables null writing only while emitting the explicit removal field and then restores the writer setting.

**Unchanged**

```json
{"title":"Example","content":"Updated text"}
```

**Removed**

```json
{"title":"Example","content":"Updated text","location":null}
```

**Replaced**

```json
{"title":"Example","content":"Updated text","location":{"latitude":52.2297,"longitude":21.0122,"address":"Warsaw, Poland"}}
```

A replacement without an address omits the nested address property. The server stores null and clears any prior address. On creation, both an absent location and an explicit null mean no location.

The editor still calls `createNoteOnce` with its existing one-shot request body. The body reports `isOneShot()` and rejects a second write. An ambiguous creation remains blocked on retry and the editor retains the existing confirmed-note and attachment recovery behaviour.

## Room and editor saves

Room version 3 adds nullable REAL `latitude`, REAL `longitude` and TEXT `locationAddress` columns. The version 2 migration keeps existing identifiers, owners, note content, timestamps and the unique owner/remote ID index. The earlier migration remains registered, allowing a version 1 database to upgrade through both steps. A fresh database uses the same version 3 schema and production filename.

Both list sync and individual persistence merge unknown locations with the owner-scoped cached row inside a Room transaction. The bulk replacement preserves matching local IDs. Confirmed server responses supply saved locations, and cached rows remain available across restarts and offline reads. Rejected saves leave the stored row intact.

`NoteEditorViewModel.save()` accepts an optional final location argument for direct callers. The editor uses the staged change by default. Location is persisted with the authoritative note response before photo synchronisation. A partial attachment failure keeps the confirmed note data, and a response from the post-attachment refresh is mapped under the same cache rules.

## Data integration verification

Run the following on Windows with a clean API 35 emulator selected. Set `ANDROID_SERIAL` to that emulator's serial.

```cmd
set "ANDROID_SERIAL=emulator-5554"
gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:connectedDebugAndroidTest
git diff --check
```

The debug build passed and the clean API 35 emulator ran 68 instrumented tests with zero failures or skips. This preserves the 57 existing tests and adds 11 location tests. The JVM test task reported `NO-SOURCE`. The suite covers actual Retrofit JSON bodies, the editor's one-shot body and uncertainty handling, Room upgrades from versions 1 and 2, fresh version 3 creation, reopening the database, and cache ownership. Attachment, gallery and viewer regressions passed.

Tests use synthetic data, temporary SQLite files and intercepted or fake HTTP responses. The viewer recreation fixture requires a clean emulator with no QuickNote session and an active editor. It waits for the lifecycle-aware attachment collector to render the staged rows before testing recreation. The final run used a separate API 35 emulator with a fresh data directory.

## Device location provider

`DeviceLocationProvider.acquire()` returns one result per explicit call. The fused implementation uses the application context and Google Play services Location `21.4.0`, resolved on both debug classpaths. It checks foreground permission, device location settings and Play services availability before dispatching `getCurrentLocation()`. The provider supports the app's Android API 24 minimum. The manifest declares foreground coarse and fine location. The editor uses `LocationPermissionState.foregroundPermissions()` in a single AndroidX permission request and re-reads the resulting grant. On Android 12 and later, users can grant approximate access even when both permissions are requested. See the [Play services setup guide](https://developers.google.com/android/guides/setup) and [Android runtime location permissions](https://developer.android.com/develop/sensors-and-location/location/permissions/runtime).

| Setting | Policy |
| --- | --- |
| Precise permission | High accuracy priority |
| Approximate permission | Balanced power priority |
| Granularity | Current permission level |
| Maximum cached fix age | 30 seconds |
| Fused request duration | 15 seconds |
| Coroutine deadline | 20 seconds |

The fused API can satisfy the request with a recent cached fix. The provider independently checks its age using elapsed realtime and rejects missing, future or stale timestamps. It validates coordinates with `NoteLocation` and accepts valid approximate fixes, zeroes, boundaries and simulated fixes. Accuracy in metres is optional, and supplied values must be finite and non-negative. Permission granularity and measured accuracy are carried separately alongside age. The resulting `NoteLocation` has a null address. Device conditions affect availability, and the provider does not require an Internet connection. See the [fused client reference](https://developers.google.com/android/reference/com/google/android/gms/location/FusedLocationProviderClient) and [current request configuration](https://developers.google.com/android/reference/com/google/android/gms/location/CurrentLocationRequest.Builder).

Results distinguish success, permission required or changed, disabled location, unavailable Play services, unavailable fix, timeout, invalid or stale fix, and unexpected provider failure. A null result from Play services is unavailable. The coroutine's own deadline returns timeout, while caller cancellation propagates. Each request owns its cancellation token. Cancellation and timeout cancel it, and callback completion is guarded so a late callback cannot deliver coordinates. Permission is checked again after acquisition. A changed grant, including a downgrade to approximate, requires a new explicit request. Android can also restart the app process after that downgrade, so a restored editor must re-read the current permission.

The provider keeps acquisition in memory. The editor owns the request, its cancellation and the decision to stage a fix.

Provider tests use controlled Google Tasks and synthetic monotonic timestamps. The manual editor checklist includes physical-device acquisition and emulator location simulation.

### Provider verification

The final debug build passed on the disposable API 35 emulator. `connectedDebugAndroidTest` passed **86 tests**, including all 68 existing tests and 18 new provider tests, with zero failures and zero skips. The first install attempt stopped before instrumentation because the emulator's Android services were still starting. The successful run waited for those services to stabilise. `testDebugUnitTest` reported `NO-SOURCE`.

The new tests cover both permission levels, revocation and downgrade, unavailable services, exact request settings, synthetic cached fixes, age and accuracy validation, provider errors, cancellation, timeout, immediate completion and late callbacks. Gradle confirmed `21.4.0` on both debug classpaths.

```cmd
gradlew.bat :app:dependencyInsight --dependency play-services-location --configuration debugCompileClasspath
gradlew.bat :app:dependencyInsight --dependency play-services-location --configuration debugRuntimeClasspath
```

## Note editor

The note editor loads the saved location from the owner-scoped note. Its retained ViewModel keeps one optional `NoteLocationChange` and derives the displayed location from that change and the saved note. Add and Replace stage a validated device fix before attempting address resolution. Remove stages an explicit removal for a saved location, or clears an unsaved addition on a note that started without a location. Undo restores the complete saved state, including its address. Reacquiring identical coordinates with the same address normalises to `Unchanged`.

Only Add or Replace can initiate permission handling. The editor uses a single Activity Result launcher for both foreground permissions, reads the current grant after the callback, and accepts approximate access without requesting an upgrade. It gives a rationale where Android recommends one and can offer an explicit App settings action after denial. Returning from settings requires a new Add or Replace action. Acquired approximate readings are labelled and displayed with fewer decimal places. Reported accuracy, when available, and fix age belong to the in-memory reading. Saved locations display their coordinates and any saved address without assuming an accuracy or permission level.

A pending permission action and an active acquisition share the editor operation guard. The editor defers permission results until it is resumed. One ViewModel job owns each acquisition and uses a generation check and live session and permission checks before accepting a result. Cancel, leaving the editor, ViewModel clearance and session invalidation cancel the job. A normal stop cancels active acquisition and returning to the editor does not restart it. A configuration-change stop retains the original job, permission action and staged edit. Results can be applied only when the editor is resumed. Session revisions invalidate a previous editor even when the same account signs back in. The session observer is removed when the ViewModel clears.

After process death the existing editor restoration reloads the authoritative owner-scoped note. Unsaved location edits, acquisition metadata and permission action ownership are lost. A new ViewModel uses a fresh Activity Result registry key. A permission result from the old editor cannot be delivered to the restored editor's launcher. Android may restart the process after a precise-to-approximate downgrade. Any later acquisition uses the current grant.

Location errors and cancellation preserve the effective location and the prior edit. Feedback is separate from attachment errors and includes denial, changed access, disabled location, unavailable Play services or fix, timeout, invalid or stale data and provider failure. Coordinates and authentication information are kept out of logs. Text can still be edited during acquisition. Save, delete, camera, gallery, attachment edits and retries, the photo viewer and dictation are guarded against conflicting location operations. Back cancels the location operation and uses the existing general discard confirmation if there are unsaved changes. Declining to discard preserves the draft. Viewing a saved location or changing only acquisition metadata does not make the note dirty.

### Saving and attachment recovery

Save takes the pending location change into the existing authenticated note request. `Unchanged` omits the field, `Removed` sends JSON null and `Replaced` sends the new coordinates and any address. A newly acquired location starts without an address, so it cannot carry forward an obsolete address. The editor writes confirmed note data through the existing owner-scoped Room pathway. A rejected request leaves the previous saved note and the pending edit available.

An explicit null or valid location in a successful response makes the server's value authoritative. The editor reconciles it before photo synchronisation. If a photo operation or follow-up refresh fails, the remote note ID, the confirmed location and unresolved attachment work remain available. The next Save omits the already confirmed location unless the user has staged another change. Missing or malformed refresh data preserves the last valid cached location.

If the mutation response lacks usable location data, preserving the cache does not confirm the requested edit. The editor keeps the location change pending and explains the uncertainty. A valid location value in an attachment-triggered refresh can resolve it. Otherwise the user can explicitly save again or undo the in-memory change. Undo and discard leave the server result as it stands. The editor adds no follow-up HTTP request for this case. Note creation still uses a one-shot POST. A known remote ID is retained after an attachment failure, and an ambiguous creation continues to block another POST.

### Editor verification

The final debug build succeeded. The disposable API 35 emulator `QuickNote_Task3_API_35` (`emulator-5580`) ran **108 instrumented tests**, comprising the 86 baseline tests and 22 new editor tests, with zero failures, errors or skips. The Gradle JVM unit test task reported `NO-SOURCE`.

The tests cover staged edits and dirty state, permission ownership and live grant changes, cancellation and obsolete results, session invalidation, operation guards, request JSON, cache authority and attachment recovery. Actual Activity recreation is exercised for a pending permission request, an in-flight acquisition and an unsaved location. The permission test intercepts the AndroidX request and supplies a simulated result. The layout tests use synthetic window insets for keyboard and scrolling checks. GPS, system permission dialogs and emulator location simulation still require the manual checks below.

## Address resolution and external maps

Add or Replace stages the acquired coordinates immediately and starts an independent address lookup. The editor keeps the fix's permission and accuracy metadata in memory. A successful result updates the same staged replacement without changing the coordinates. Failed or cancelled lookup leaves the location usable and preserves any previous address. Find address and Retry address lookup operate on the effective coordinates and need neither a fresh fix nor a location permission prompt. Opening a note, returning from Maps and Activity recreation do not start a lookup. An explicit lookup that adds an address to a saved coordinate-only location creates an unsaved replacement. Undo restores the whole saved location.

### Android Geocoder and address selection

The app requests at most one result from the native Geocoder using the current default locale. Geocoder may return results in another language. The availability check establishes whether Android has an implementation. Actual resolution depends on that implementation and can require Internet access. The editor explains that the system-provided service may receive the coordinates. A missing implementation, no valid result, a timeout and provider failure are distinguished by the resolver and shown as supplementary address feedback in the editor. Device location remains usable offline or when geocoding fails. [Geocoder reference](https://developer.android.com/reference/android/location/Geocoder)

On API 33 and later the callback API delivers a result or error to a cancellable suspension. The first callback wins, and late responses are ignored. On API 24 to 32 the blocking call runs on a single shared worker with no queue. Both paths have a 9-second caller deadline. Cancellation or timeout stops the editor waiting and discards results. The legacy worker attempts interruption, but a stalled system call may keep occupying that worker. Additional legacy requests fail promptly while it is occupied. The listener API provides no way to cancel the underlying request. [GeocodeListener reference](https://developer.android.com/reference/android/location/Geocoder.GeocodeListener)

For a newly acquired fix with precise permission and reported accuracy within 100 metres, the resolver prefers the first valid full address line or combines usable street, locality, administrative area, country and postal code components. The description is an estimate for the coordinates. Approximate fixes, fixes with unknown or larger accuracy and saved locations with no acquisition metadata use locality, administrative area and country only. Duplicate structured components are removed. A shorter valid area description can replace an unusable full line. The existing note validator rejects blank, invalid and overlong values. Android Address objects and lookup metadata remain outside Room and the API.

### Ownership, saving and map launch

The ViewModel owns one address job and guards its result by generation, effective location, foreground state and authenticated session. Replace, Remove, Undo, Save, Cancel address lookup, leaving the editor, normal backgrounding, session invalidation and ViewModel clearance invalidate the appropriate lookup. Recreation retains a valid request and its staged result without launching another lookup. After process death the unsaved address and lookup are lost along with the unsaved coordinates.

Save stays enabled while only the address is pending. It captures the current mutation and cancels any in-flight lookup before sending the existing authenticated note request. The three-state JSON contract and the owner-scoped Room confirmation pathway still apply. A confirmed address survives an attachment failure, and attachment recovery omits the already confirmed location. A late Geocoder response cannot initiate a save or another HTTP request. Uncertain creation and incomplete authoritative responses retain their existing handling.

Open in Maps is an explicit action for the effective saved or staged location. The app attempts a generic `geo:0,0?q=latitude,longitude` ACTION_VIEW intent and, if it cannot launch one, tries the fixed HTTPS Google Maps search URL with `api=1` and an encoded coordinate query. It uses the original validated numbers and decimal points regardless of locale. Only coordinates are shared with the external app or browser. A successful map launch cancels any lookup and leaving Maps preserves the in-memory draft. [Android map intents](https://developers.google.com/maps/documentation/android-sdk/intents), [Google Maps URLs](https://developers.google.com/maps/documentation/urls/get-started), [Android package visibility](https://developer.android.com/training/package-visibility/use-cases)

### Task 4 verification

The final debug build succeeded. The disposable `QuickNote_Task4_API_35` emulator (`emulator-5580`, API 35) ran **131 instrumented tests**, comprising 108 baseline tests and 23 new tests, with zero failures, errors or skips in the XML report. The Gradle JVM unit test task reported `NO-SOURCE`.

The new tests cover synthetic Geocoder callbacks, Unicode and address selection, the legacy worker's deadline and lack of a queue, editor ownership and cancellation, saving during lookup, attachment recovery, and map intents and fallback. The suite uses actual Activity recreation with a fake resolver and map launcher. The API 24 to 32 strategy was exercised with an injected blocking implementation on API 35. Native legacy-device Geocoder, real network geocoding and external map handlers still need manual verification.

### Manual verification checklist for Task 5

These checks remain to be performed in an isolated test environment with synthetic notes.

- Open a new note and a saved note with an address. Verify that opening either editor leaves the permission dialog closed.
- Add a location and exercise the real Android permission dialog with approximate access, precise access, denial and repeated denial. Rotate while the dialog is visible and verify that it appears only once. Return from App settings and confirm that acquisition needs a fresh action.
- Verify a physical-device fix and a simulated emulator fix. Check approximate formatting, reported accuracy, device location disabled and cancellation while replacing a location.
- Rotate during acquisition and with a staged draft. Background the app during acquisition, then return. Check account changes and process restart after a permission downgrade.
- Save, reopen, replace, remove and undo. Discard a location-only edit. Exercise a note save with a failed photo operation and retry the attachment work.
- Check keyboard, scrolling, TalkBack and long addresses in portrait and landscape.
- Exercise successful reverse geocoding, lack of connectivity and an unavailable geocoder. Check that approximate readings show an area description. Cancel lookup, retry explicitly and save while lookup is still pending.
- Open a staged location in Maps and a saved location with Android location permission denied. Confirm that returning preserves the text, location and attachment drafts and starts no further work. Check the browser fallback without a geo handler, and the error when neither handler is available.
- Rotate during lookup, background and return, then exercise process restart. Verify camera, gallery, viewer, dictation and attachment recovery alongside the location workflow.
