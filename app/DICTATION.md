# Dictation languages

| Selector label | BCP 47 tag |
| --- | --- |
| Português (Portugal) | `pt-PT` |
| English (United Kingdom) | `en-GB` |
| Polski (Polska) | `pl-PL` |

`DictationLanguage` defines the supported order above and references Android string resources for the labels. Portuguese (Portugal) is the default regardless of the device locale. The app interface remains in British English.

`DictationPreferences` uses the application context to open the private `quicknote_dictation` SharedPreferences file. It stores only the BCP 47 tag under `language_tag`. Changes update the in-process preference immediately and are written to disk asynchronously using `apply()`, so the selection survives activity recreation and normal app restarts. The setting is shared across sign-ins on the same app installation. It has no dependency on session tokens, note content or the backend. The preference file is excluded from Android backup and device transfer.

Missing values, unrecognised tags, malformed tags and values of the wrong type resolve to Portuguese (Portugal). Reads leave the stored value intact. Selecting a supported language replaces that value and preserves other keys.

## Verification

The instrumented tests cover supported tags, labels and order, the default, round trips across preference instances, invalid values and preservation of unrelated keys. Each test opens a uniquely named fixture file and deletes it afterwards. Run the tests with `.\gradlew.bat :app:connectedDebugAndroidTest --console=plain`.

The 13 December 2026 regression ran on a disposable API 35 emulator. Both corrected editor tests passed in three consecutive focused runs. The full Gradle run succeeded, and its instrumented XML recorded 137 tests, 0 failures, 0 errors and 0 skipped. All six dictation tests passed. The JVM test task reported `NO-SOURCE`.

The permission fixture uses the real activity-result registry with a test contract that bypasses AndroidX's immediate result for permissions pre-granted during installation. The address fixture waits for the enriched location to appear in editor state before saving.

## Task 2

Task 2 will add the language selector and pass the selected tag to the speech recogniser. The editor currently continues to request `pt-PT`. Real speech recognition, including English and Polish on a physical device, remains to be verified.
