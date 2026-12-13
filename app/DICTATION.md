# Dictation languages

| Button | Dialog label | BCP 47 tag |
| --- | --- | --- |
| PT | Português (Portugal) | `pt-PT` |
| EN | English (United Kingdom) | `en-GB` |
| PL | Polski (Polska) | `pl-PL` |

`DictationLanguage` defines the supported order above and references Android string resources for the labels. Portuguese (Portugal) is the default regardless of the device locale. The app interface remains in British English.

`DictationPreferences` uses the application context to open the private `quicknote_dictation` SharedPreferences file. It stores only the BCP 47 tag under `language_tag`. Changes update the in-process preference immediately and are written to disk asynchronously using `apply()`, so the selection survives activity recreation and normal app restarts. The setting is shared across sign-ins on the same app installation. It has no dependency on session tokens, note content or the backend. The preference file is excluded from Android backup and device transfer.

Missing values, unrecognised tags, malformed tags and values of the wrong type resolve to Portuguese (Portugal). Reads leave the stored value intact. Selecting a supported language replaces that value and preserves other keys.

## Verification

The instrumented tests cover supported tags, labels and order, the default, round trips across preference instances, invalid values and preservation of unrelated keys. Each test opens a uniquely named fixture file and deletes it afterwards. Run the tests with `.\gradlew.bat :app:connectedDebugAndroidTest --console=plain`.

The 13 December 2026 regression ran on a disposable API 35 emulator. Both corrected editor tests passed in three consecutive focused runs. The full Gradle run succeeded, and its instrumented XML recorded 137 tests, 0 failures, 0 errors and 0 skipped. All six dictation tests passed. The JVM test task reported `NO-SOURCE`.

The permission fixture uses the real activity-result registry with a test contract that bypasses AndroidX's immediate result for permissions pre-granted during installation. The address fixture waits for the enriched location to appear in editor state before saving.

## Task 2

The note editor shows PT, EN or PL next to the microphone. Tap the code to open **Dictation language** with the saved option selected. **OK** saves the choice and updates the button and its accessibility description. **Cancel** or Back leaves the preference as it was. The choice is available after activity recreation, normal app restarts and sign-in changes. Changing it neither requests microphone access nor changes the note draft.

One microphone tap captures the current choice for a free-form Android `SpeechRecognizer` request. The app sets `RecognizerIntent.EXTRA_LANGUAGE` to exactly `pt-PT`, `en-GB` or `pl-PL`. The top final result is appended to the current editor text with spacing as needed. Dictation leaves saving to the user.

When microphone access is needed, the app requests `RECORD_AUDIO` and waits for the result. It checks the current grant again before listening and starts only if the original editor is resumed and still valid. The microphone and language selector are unavailable while a permission request or recognition attempt is in progress. A denied grant produces feedback and the user can tap the microphone again.

The app releases the recogniser after a result or error. It cancels recognition when the editor pauses, closes, is recreated, loses session access or begins a conflicting action. Leaving the editor in the background or recreating it discards the pending dictation action even if the permission result later arrives. Callbacks from obsolete attempts are ignored.

The editor reports an unavailable recognition service, missing microphone permission, language support or availability errors, network errors, no speech or match, and other recognition failures. Language support depends on the installed recogniser and its available models. The app always requests the selected language and leaves retries to the user.

### Task 2 verification

The instrumented fixtures exercise the selector, exact intent tags, permission denial and recovery, error handling, draft preservation, callback rejection and lifecycle clean-up without a live microphone, recognition service or production network traffic. The editor layout regression checks the microphone, selector and Save note controls in portrait and landscape with simulated keyboard insets.

On 13 December 2026, `.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:connectedDebugAndroidTest --console=plain` exited with code 0 on the isolated disposable API 35 emulator. The final XML records 146 tests, 0 failures, 0 errors and 0 skipped. The total includes all 137 existing tests and 9 new editor dictation tests. The JVM test task reported `NO-SOURCE`.

The first connected run recorded seven dialog focus timeouts while the emulator's System UI error dialog held focus. After restarting System UI, the second run had one new lifecycle test failure because Espresso could not tap the partially visible toolbar Back button. The lifecycle test now uses Android's Back action. The existing location permission and address tests passed the final run.

Physical-device verification remains outstanding for live Portuguese, English and Polish dictation, real microphone prompts, provider-specific language errors and keyboard behaviour.
