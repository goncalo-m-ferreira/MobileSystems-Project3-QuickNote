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

## Task 3 review

A recognition attempt expires after 60 seconds if the service has delivered neither a final result nor an error. The editor cancels and releases the recogniser, restores the dictation controls when the editor is available, and ignores results that arrive afterwards. A timeout does not retry or change the language.

Dictation requires a compatible installed recognition service. Supported languages and offline models vary by service and device. Depending on the provider and its configuration, recognition may depend on a network connection and the installed service may send microphone audio to remote servers for processing. QuickNote does not record audio files or log recognised text. [Android SpeechRecognizer reference](https://developer.android.com/reference/android/speech/SpeechRecognizer)

### Task 3 verification

On 13 December 2026, `.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest :app:connectedDebugAndroidTest --console=plain` exited with code 0 on the isolated disposable API 35 emulator. The final XML records 147 tests, 0 failures, 0 errors and 0 skipped. The total includes all 146 previous tests and one new test that simulates a silent recogniser, checks release and control recovery, and rejects late callbacks during a subsequent attempt. The JVM test task reported `NO-SOURCE`.

### Deferred physical-device checklist

| ID | Status | Steps | Expected result |
| --- | --- | --- | --- |
| DIC-01 | PENDING | On a fresh installation, confirm PT is displayed. Tap the microphone and dictate a short European Portuguese sentence. | The Portuguese result is appended once and the draft stays open. |
| DIC-02 | PENDING | Confirm English (United Kingdom), then dictate a short British English sentence. | EN stays selected and the British English result is appended once. |
| DIC-03 | PENDING | Confirm Polski (Polska), then dictate a short Polish sentence. | PL stays selected and the Polish result is appended once. |
| DIC-04 | PENDING | Start with EN, choose PL and cancel. Reopen, confirm PL, relaunch the app and sign out and back in. | Cancel keeps EN. Confirming changes the label to PL and persists it across relaunch and sign-in. Selection alone neither prompts for microphone access nor dirties the draft. |
| DIC-05 | PENDING | Revoke microphone access. Tap the microphone, deny the request, then grant access on a later tap or in system settings. | Denial leaves the draft unchanged and restores the controls. A later permitted tap starts dictation in the chosen language. |
| DIC-06 | PENDING | Try silence, a provider without support for the selected language or model, and a network interruption with a network-dependent provider. | The editor reports the error or times out, restores controls and keeps the selected language and existing text. |
| DIC-07 | PENDING | Type a prefix, start dictation, edit the draft while listening, then dictate again. | Latest manual text and prior dictated text remain intact. Each completed attempt appends one result. |
| DIC-08 | PENDING | While listening, background and return to the app. Repeat while rotating to recreate the editor. | The draft survives, the old attempt is released, late results are ignored and recording does not restart. |
| DIC-09 | PENDING | Begin dictation, then use an available conflicting action such as location, camera, gallery, viewing an attachment, Save, or Back to the discard confirmation. | The editor action remains usable. Dictation is cancelled and a late result cannot write into the draft or alter the discard decision. |
| DIC-10 | PENDING | Dictate into a draft, save it manually, and reopen it. | The saved note contains the dictated text exactly once. Dictation alone does not save it. |
| DIC-11 | PENDING | Check a narrow phone in portrait and landscape with the keyboard shown and hidden. Navigate with TalkBack. | The microphone, selector and Save remain accessible without overlap. TalkBack announces the full selected language. |
| DIC-12 | PENDING | Start dictation, then invalidate or replace the session in the validation environment. Repeat with the same account. | The obsolete editor closes and releases recognition. Late results do not alter any draft, and the language preference is retained. |
