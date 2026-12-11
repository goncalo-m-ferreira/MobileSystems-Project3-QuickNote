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

`NoteEditorViewModel.save()` accepts the location change as an optional final argument. Existing editor calls omit it. Location is persisted with the authoritative note response before photo synchronisation. A partial attachment failure keeps the confirmed note data, and a response from the post-attachment refresh is mapped under the same cache rules.

## Verification

Run the following on Windows with a clean API 35 emulator selected. Set `ANDROID_SERIAL` to that emulator's serial.

```cmd
set "ANDROID_SERIAL=emulator-5554"
gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:connectedDebugAndroidTest
git diff --check
```

The debug build passed and the clean API 35 emulator ran 68 instrumented tests with zero failures or skips. This preserves the 57 existing tests and adds 11 location tests. The JVM test task reported `NO-SOURCE`. The suite covers actual Retrofit JSON bodies, the editor's one-shot body and uncertainty handling, Room upgrades from versions 1 and 2, fresh version 3 creation, reopening the database, and cache ownership. Attachment, gallery and viewer regressions passed.

Tests use synthetic data, temporary SQLite files and intercepted or fake HTTP responses. The viewer recreation fixture requires a clean emulator with no QuickNote session and an active editor. It waits for the lifecycle-aware attachment collector to render the staged rows before testing recreation. The final run used a separate API 35 emulator with a fresh data directory.

## Device location provider

`DeviceLocationProvider.acquire()` returns one result per explicit call. The fused implementation uses the application context and Google Play services Location `21.4.0`, resolved on both debug classpaths. It checks foreground permission, device location settings and Play services availability before dispatching `getCurrentLocation()`. The provider supports the app's Android API 24 minimum. The manifest declares foreground coarse and fine location. When the editor is ready to request permission, it can use `LocationPermissionState.foregroundPermissions()` in a single AndroidX permission request and re-read the resulting grant. On Android 12 and later, users can grant approximate access even when both permissions are requested. See the [Play services setup guide](https://developers.google.com/android/guides/setup) and [Android runtime location permissions](https://developer.android.com/develop/sensors-and-location/location/permissions/runtime).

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

The provider keeps acquisition in memory. The editor will own the request and its cancellation. It should prevent duplicate launches, cancel when the editing session ends or the account changes, and verify the current account and session before accepting any result. Preserve the existing saved or pending location if acquisition fails. Track a permission request across recreation to avoid launching duplicate dialogs. Persist a location only through the existing note save flow when the user confirms the edit.

Physical-device acquisition and emulator location simulation will be verified after editor integration. Automated tests use controlled Google Tasks and synthetic monotonic timestamps.

### Provider verification

The final debug build passed on the disposable API 35 emulator. `connectedDebugAndroidTest` passed **86 tests**, including all 68 existing tests and 18 new provider tests, with zero failures and zero skips. The first install attempt stopped before instrumentation because the emulator's Android services were still starting. The successful run waited for those services to stabilise. `testDebugUnitTest` reported `NO-SOURCE`.

The new tests cover both permission levels, revocation and downgrade, unavailable services, exact request settings, synthetic cached fixes, age and accuracy validation, provider errors, cancellation, timeout, immediate completion and late callbacks. Gradle confirmed `21.4.0` on both debug classpaths.

```cmd
gradlew.bat :app:dependencyInsight --dependency play-services-location --configuration debugCompileClasspath
gradlew.bat :app:dependencyInsight --dependency play-services-location --configuration debugRuntimeClasspath
```

## Next implementation task

Connect the three location intentions and the provider to staged editor state, acquisition controls and discard behaviour. Launch foreground permission requests only from an explicit user action. Test the eventual UI against synthetic locations and isolated responses.
