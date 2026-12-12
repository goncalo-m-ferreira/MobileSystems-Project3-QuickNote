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

## Final review and verification (Task 5)

### Independent technical review findings

An independent source and test review was completed across location acquisition (`FusedDeviceLocationProvider`, `LocationPermissionState`), reverse geocoding (`AndroidLocationAddressResolver`), external map navigation (`LocationMapLauncher`), the three-state mutation and Room persistence pipeline (`NoteRequest`, `ApiNoteMapper`, `NoteDao`, `AppDatabase`, `MainActivity`), and the editor lifecycle and regression surface (`NoteEditorViewModel`, `NoteEditActivity`, `SessionManager`, attachments, gallery import, photo viewer and dictation).

- **Critical, high or medium defects identified:** None.
- **Minor observations (no code change justified):**
  - Returning to `NoteEditActivity` after granting location permission in Android App settings leaves the prior `PERMISSION_DENIED` feedback and Settings shortcut visible until the user starts a fresh Add or Replace action, at which point acquisition proceeds immediately without reopening Settings.
  - On API 24 to 32, a stalled platform `Geocoder.getFromLocation` call that ignores thread interruption continues occupying the single-threaded `legacyWorker` until it finishes, while subsequent legacy lookups fail promptly without queueing. This is an inherent platform limitation documented in the design.
- **Corrections made:** None. Existing production code and automated tests already satisfied all acquisition, reverse geocoding, persistence, map navigation and regression requirements without introducing unnecessary churn.

### Automated verification results

Run on Windows with a clean disposable API 35 emulator (`QuickNote_Task5_API_35`, `emulator-5580`) isolated from other connected devices:

```cmd
set ANDROID_SERIAL=emulator-5580
gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:connectedDebugAndroidTest --console=plain
```

- `:app:assembleDebug`: succeeded (`BUILD SUCCESSFUL`).
- `:app:testDebugUnitTest`: `NO-SOURCE` (no JVM unit tests in the project).
- `:app:connectedDebugAndroidTest`: **131 tests passed**, 0 failures, 0 errors, 0 skipped (`244.469 s` in the XML report `TEST-QuickNote_Task5_API_35(AVD) - 15-_app-.xml`), preserving all existing editor, attachment, gallery, photo viewer, Room and location tests.
- The disposable AVD and its temporary data directory were shut down and deleted after verification.

### Remaining limitations

- Automated tests use synthetic coordinates, fake tasks/callbacks, fake HTTP/DAO doubles where applicable, and an injected blocking implementation on API 35 to exercise the API 24 to 32 strategy.
- Real Google Play services Fused Location Provider fixes, physical-device GPS/network location, real Android runtime permission dialogues (including approximate/precise choice and permission-downgrade process restart), real network reverse geocoding (on both API 33+ and real API 24 to 32 devices), real external map/browser handlers, and end-to-end backend/attachment recovery against an isolated server have not yet been manually validated and remain `PENDING` below.

### Manual verification checklist

Execute all checks in an isolated test environment using synthetic accounts, synthetic notes and synthetic photos. Do not trigger deliberate failures against the production backend.

#### A. Location acquisition and real Android permissions

| ID | Device | Preconditions | Steps | Expected result | Status |
| --- | --- | --- | --- | --- | --- |
| LOC-A1 | Physical Pixel 7a | Signed in; location permission not granted (`NONE`); saved note with existing location and a new note available. | Open a new note, return, then open the saved located note. | Neither editor triggers a permission prompt or acquires location automatically. | PENDING |
| LOC-A2 | Physical Pixel 7a | Signed in; location permission not granted; on a new note. | Tap **Add location** and grant **Approximate** location in the Android permission dialogue. | Coarse and fine permissions are requested together; approximate access is accepted without prompting for an upgrade; coordinates show the approximate label and two-decimal display. | PENDING |
| LOC-A3 | Physical Pixel 7a | Signed in; location permission granted as **Precise**; device GPS enabled; on a new note. | Tap **Add location**. | Acquires a current fix with high-accuracy priority, shows six-decimal coordinates and reported accuracy in metres, and marks the change pending Save. | PENDING |
| LOC-A4 | Physical Pixel 7a | Signed in; location permission not granted; on a new note. | Tap **Add location** and tap **Don't allow** once; tap **Add location** again to view rationale, tap **Continue**, and deny permanently (**Don't allow**). | First denial shows denial feedback while keeping editing and Save enabled; second attempt shows rationale first; permanent denial reveals **App settings**. | PENDING |
| LOC-A5 | Physical Pixel 7a | Following LOC-A4 with **App settings** visible. | Tap **App settings**, grant location permission in Android Settings, press Back to return to QuickNote, then tap **Add location**. | Returning from Settings does not automatically acquire location; tapping **Add location** starts acquisition cleanly. | PENDING |
| LOC-A6 | Physical Pixel 7a | Location permission granted; device location toggle turned **Off**. | Tap **Add location** on a new note (or **Replace location** on a located note). | Reports that device location is turned off, preserves any existing draft/location, and keeps Save available. | PENDING |
| LOC-A7 | API 35 Emulator | Location permission granted; emulator extended controls open to Location. | Set a synthetic coordinate point in emulator controls, tap **Add location** in QuickNote, wait for fix, then start **Replace location** and tap **Cancel location request** before completion. | Synthetic coordinates stage properly; cancelling stops the active request and preserves the previously staged or saved location. | PENDING |

#### B. Address resolution and network failure

| ID | Device | Preconditions | Steps | Expected result | Status |
| --- | --- | --- | --- | --- | --- |
| LOC-B1 | Physical Pixel 7a | Signed in; precise permission; Internet enabled; on a new note. | Tap **Add location** and wait for fix and reverse geocoding. | Coordinates appear immediately while address lookup shows `Finding address…`, then resolves to a street/area description without changing coordinates. | PENDING |
| LOC-B2 | Physical Pixel 7a | Signed in; **Approximate** permission; Internet enabled. | Tap **Add location** and wait for reverse geocoding. | Resolved address uses area-level components (locality, administrative area, country) without street or house number. | PENDING |
| LOC-B3 | API 35 Emulator / Pixel 7a | Signed in; location granted; device in Aeroplane mode or offline (or unresolvable ocean coordinates on emulator). | Tap **Add location** and wait for lookup timeout or failure. | Coordinates remain staged and usable; status shows `Address unavailable. You can still use the coordinates.` with **Retry address lookup**; Save remains enabled. | PENDING |
| LOC-B4 | Physical Pixel 7a | Coordinate-only location staged after LOC-B3; Internet restored. | Tap **Retry address lookup** without tapping **Replace location**. | Resolves the address for the existing coordinates without reacquiring GPS or prompting for location permission. | PENDING |
| LOC-B5 | Physical Pixel 7a | Located note without an address saved; location permission **revoked** in Settings. | Reopen the saved note and tap **Find address**; also test tapping **Cancel address lookup** during a slow lookup. | Explicit lookup runs without requesting location permission and marks an unsaved change only when an address is added; cancelling stops waiting and keeps coordinates intact. | PENDING |
| LOC-B6 | Physical Pixel 7a | Saved note with an existing address; Internet disabled. | Tap **Find address** (if available) or stage replacement, fail lookup, then tap **Undo location change**. | Failed lookup never overwrites or removes an existing saved address; Undo restores the full saved coordinates and address. | PENDING |
| LOC-B7 | API 24 to 32 device (if available) | Legacy Android device (API 24 to 32) with Internet enabled and offline. | Repeat LOC-B1 and LOC-B3 on the legacy device. | Legacy `Geocoder` executes off the main thread without ANR or UI freeze and recovers cleanly after timeout or failure. | PENDING |

#### C. Location editing, Save, reopening and persistence

| ID | Device | Preconditions | Steps | Expected result | Status |
| --- | --- | --- | --- | --- | --- |
| LOC-C1 | Physical Pixel 7a | Signed in; new note with title, body and newly acquired location + address. | Tap **Save note**, reopen the note from the list, then force-close and reopen the app offline. | Coordinates and address persist on the server and in Room cache across reopen and offline restart. | PENDING |
| LOC-C2 | Physical Pixel 7a | Saved note with location from LOC-C1; Internet enabled. | Tap **Replace location**, acquire new coordinates, tap **Save note** while `Finding address…` is still active, then reopen the saved note. | Save succeeds immediately with the captured coordinates without waiting for geocoding; late address lookup does not trigger another save or overwrite the saved note. | PENDING |
| LOC-C3 | Physical Pixel 7a | Saved note with location; Internet enabled. | Tap **Remove location**, verify pending removal notice, then tap **Save note** and reopen the note. | Sends explicit removal; reopened note shows `No location attached.` and no cached coordinates or address. | PENDING |
| LOC-C4 | Physical Pixel 7a | Saved note with location and address. | Tap **Add/Replace location** or **Remove location**, then tap **Undo location change**; repeat and tap **Back** instead of Undo, then choose **Discard and leave**. | Undo restores the original location and clears dirty state; Back prompts to discard a location-only edit, and discarding leaves the authoritative saved note untouched. | PENDING |
| LOC-C5 | Physical Pixel 7a | Saved note with location and address. | Tap **Back** without changes, verify no prompt; make a location-only edit, tap **Back**, and tap **Cancel** in the discard dialogue. | Unchanged located note closes without prompt; cancelling discard keeps the staged location draft intact. | PENDING |

#### D. External Maps navigation and return to QuickNote

| ID | Device | Preconditions | Steps | Expected result | Status |
| --- | --- | --- | --- | --- | --- |
| LOC-D1 | Physical Pixel 7a | Unsaved note with newly staged location (before Save) and unsaved text edits. | Tap **Open in Maps**, observe the external map app, then press Back to return to QuickNote. | Map opens at the exact coordinates; returning preserves unsaved text, staged location and attachments without reacquiring GPS, resolving address or saving. | PENDING |
| LOC-D2 | Physical Pixel 7a | Saved note with location; location permission **denied/revoked** for QuickNote. | Open the saved note and tap **Open in Maps**. | Opens Maps successfully without requesting device location permission. | PENDING |
| LOC-D3 | API 35 Emulator (AOSP / no Maps app) | Emulator with a browser installed and no `geo:` handler app; note with location. | Tap **Open in Maps**. | Falls back to the HTTPS Google Maps search URL in the browser with encoded coordinates and no note title, content, address or credentials. | PENDING |
| LOC-D4 | API 35 Emulator (or isolated profile) | Test device/profile with both `geo:` handlers and browsers disabled/absent; note with location. | Tap **Open in Maps**. | Shows `Could not open this location in a map app or browser.` cleanly without crashing. | PENDING |

#### E. Rotation, cancellation and process restoration

| ID | Device | Preconditions | Steps | Expected result | Status |
| --- | --- | --- | --- | --- | --- |
| LOC-E1 | Physical Pixel 7a | Location permission not granted; auto-rotate enabled. | Tap **Add location** so the Android permission dialogue opens; rotate the device from portrait to landscape and grant access. | Permission dialogue appears once (no duplicate request on rotation) and acquisition proceeds after granting. | PENDING |
| LOC-E2 | Physical Pixel 7a | Auto-rotate enabled; note with text draft. | Tap **Add/Replace location**, rotate during `Getting your current location…`, wait for coordinates, then rotate again during `Finding address…`. | Single acquisition and single lookup complete without duplication; text and staged location survive both rotations. | PENDING |
| LOC-E3 | Physical Pixel 7a | Auto-rotate enabled; note editor open. | Tap **Add location**, press the system **Home** button during acquisition, wait 3 seconds, then return to QuickNote. | Backgrounding cancels active acquisition and any in-flight address lookup; returning shows cancelled feedback and does not auto-restart acquisition. | PENDING |
| LOC-E4 | Physical Pixel 7a | Note open with **Precise** permission granted and unsaved location draft. | Switch to Android Settings, downgrade QuickNote location permission from **Precise** to **Approximate** (triggering process restart), and return to QuickNote. | Restored editor reloads the authoritative saved note, does not automatically reacquire location, and uses the downgraded grant on the next explicit request. | PENDING |
| LOC-E5 | Physical Pixel 7a | Account A signed in; note editor open with staged location. | Switch or invalidate session externally (e.g. sign in again via test harness or clear session), or test Account B opening notes. | Invalidated editor closes cleanly and cannot apply stale location results; Account B never sees Account A's cached locations. | PENDING |

#### F. Attachment, viewer, dictation and editor regressions

| ID | Device | Preconditions | Steps | Expected result | Status |
| --- | --- | --- | --- | --- | --- |
| LOC-F1 | Physical Pixel 7a | Saved or new note with location; Gallery has synthetic photos. | Attach multiple photos via **Camera** and **Gallery**, open a thumbnail in the full-screen **Photo viewer**, pinch-zoom, page and close. | Location controls do not block camera, gallery or viewer; closing the viewer preserves text, location draft and attachments. | PENDING |
| LOC-F2 | Physical Pixel 7a | Located note with pending photo attachments; isolated failure scenario (e.g. oversized/rejected photo or simulated offline after note save in isolated environment). | Save the note with both a location change and a failing attachment, then fix the attachment issue and tap **Save note** again. | Confirmed location and remote note ID are preserved in Room before attachment sync; retry uploads the remaining photo without failing or duplicating the note. | PENDING |
| LOC-F3 | Physical Pixel 7a | Note with location and long resolved address; both **Portrait** and **Landscape** orientations. | Open keyboard in title and content fields, dictate Portuguese (`pt-PT`) text, scroll through location and attachment sections, and enable **TalkBack** to traverse headings and live status regions. | Keyboard uses non-fullscreen mode in landscape; Save bar remains above keyboard and system bars; all location/attachment buttons meet 48 dp touch targets, long addresses wrap cleanly, dictation works and TalkBack announces headings and status updates. | PENDING |

### Interim manual verification and deferred testing

Manual verification was performed on the API 35 emulator.

- LOC-A1 to LOC-A7 initially reported PASS.
- LOC-B1, LOC-B3, LOC-B4 and LOC-B6 reported PASS.
- LOC-B2 failed intermittently during approximate location acquisition.
- LOC-A2 requires retesting because approximate acquisition later failed.
- LOC-B5 remains pending.
- LOC-B7 remains unconfirmed on a native API 24 to 32 device.
- Groups C, D, E and F remain pending.

#### Approximate location investigation

Approximate acquisition intermittently returned InvalidOrStale after switching permission granularity.

An independent investigation attempted to reproduce the issue on a disposable API 35 emulator. The fused provider returned unavailable fixes under both precise and approximate permissions. The original rejection condition could not be reproduced or established.

No production code changes were made. Temporary diagnostic source files were removed and the diagnostic emulator was stopped.

The existing 30-second freshness policy and permission safeguards remain unchanged.

#### Verification status

- Last completed automated regression: 131 instrumented tests passed.
- Failures: 0.
- Errors: 0.
- Skipped: 0.
- JVM unit tests: NO-SOURCE.

Physical-device verification on the Google Pixel 7a and outstanding manual scenarios are deferred to final project validation.

The location feature is implemented but is not yet fully manually validated. The intermittent approximate location issue remains open and may require a separate corrective branch.

Development of multilingual dictation and the UI redesign may proceed while these limitations remain documented.
