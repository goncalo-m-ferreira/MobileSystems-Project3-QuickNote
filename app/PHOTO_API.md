# Android photo API integration

Pass the complete bearer header from `SessionManager.getAuthorizationHeader()` to each plural call. Use the remote note ID and keep photo IDs as strings from deserialization through URL parameters and local keys.

| Method | Success response |
| --- | --- |
| `getNotePhotos` | `200` with `photos` ordered by `sort_order`. An owned note can return an empty list. Migrated metadata can have a null `mime_type`. |
| `uploadNoteAttachment` | `201` with a `message` and the created `photo` metadata. Send one named file part via `MultipartBody.Part.createFormData("photo", filename, requestBody)`. Use a matching JPEG, PNG or WebP content type and keep the file at or below 5 MiB. |
| `getNoteAttachment` | `200` with the original bytes. Consume the streamed body on an IO dispatcher and close it with `use`. Decode from the bytes and handle decoding failure. A legacy photo may return `application/octet-stream`. |
| `deleteNoteAttachment` | `200` with a `message`. |

| Failure | Suggested behavior for the attachment UI |
| --- | --- |
| `400` | Keep the pending photo and surface the invalid request or unsupported photo so the user can correct it. |
| `401`, `403` | Follow the existing authentication recovery flow and preserve pending edits where possible. |
| `404` | Refresh the note or attachment list. The resource may be missing or inaccessible. |
| `409` | Refresh metadata and show the ten-photo limit for plural uploads. Legacy replacement and deletion also return this status when there are multiple photos. |
| `413` | Ask the user to select or resize the photo. Check the file size locally before uploading. |
| Network exceptions, `5xx` | Preserve pending state. Refresh metadata after an uncertain upload and require user reconciliation before retrying, since the original upload may already have succeeded. Let coroutine cancellation propagate. |

## Editor behavior

The editor keeps its attachment and note-save ViewModels in the Activity's `ViewModelStore`. ViewModel operations keep running across configuration changes. The editor retains the camera filename, remote note ID, and note-creation uncertainty in `SavedStateHandle`. Staged attachments and edits live only for that editor session.

Each camera launch gets a private cache file exposed to the camera through a scoped FileProvider URI. Preparation samples the image before decoding, applies EXIF orientation, and writes a JPEG at quality 80 with a maximum dimension of 1,024 pixels. Thumbnails load serially while the editor is visible. The loader consumes each streamed photo body in a scoped block, closes it, and discards the temporary download. The editor uses a small in-memory thumbnail cache and refresh invalidates it.

After a confirmed note creation, save the Room mapping before sending attachments. Subsequent saves update that remote note ID. A lost or ambiguous creation response blocks another POST from the session. Refresh the notes list before trying to create the note again. Attachment saves delete before uploading and retain any unresolved operations. A partial save keeps the editor open and refreshes the note and its Room row after confirmed attachment mutations.

An uncertain upload remains pending while the remote list is refreshed. Counts are conservative until the pending entry is resolved. If the photo is already present, remove its pending entry. The retry dialog explains the duplicate risk and explicit approval refreshes metadata before clearing the replay block. A separate Save sends the file. Both Back controls check for unsaved text as well as pending attachment changes. Discarding closes the editor and clears local staging. Confirmed server mutations remain in effect.

The Camera and Gallery actions remain visible at capacity. Their text and icons use the subdued theme colour while disabled, and the editor shows the ten-photo limit. The editor uses a single vertical scroll area for the header, text and attachments, with the thumbnail strip scrolling horizontally. The Save bar stays above the keyboard and system insets. Confirmation actions use the QuickNote green colour locally.

A successful metadata refresh clears obsolete limit errors when server capacity is available. The pending file and partial-save counts remain available. Uncertain uploads still require explicit reconciliation.

## Gallery image preparation

The editor ViewModel accepts a batch of `content://` URIs through an application `ContentResolver`. It opens each selected URI once per batch, using the first occurrence and reporting repeated entries separately. The editor offers separate Camera and Gallery actions. Gallery uses the image-only AndroidX Photo Picker contracts available in Activity KTX 1.8.0. It launches the single picker for one remaining slot or the multiple picker with a requested maximum of ten selections for two or more slots. AndroidX can fall back to `ACTION_OPEN_DOCUMENT`, where the system may ignore the selection maximum. The ViewModel always applies the actual remaining capacity. Imports start while the URI grants are valid, through the application resolver.

The import copies at most **25 MiB per source** into a uniquely named private cache file. It counts bytes as it reads, independently of any provider-reported size, MIME type or filename. The shared camera and gallery preparer decodes sampled image data, applies EXIF orientation, preserves aspect ratio and encodes a JPEG at quality 80, up to 1,024 pixels on the longest side and **5 MiB for upload**. Transparent pixels are composited onto white for gallery imports. JPEG, PNG and WebP are supported. Other formats are accepted when Android's decoder can read them. HEIC support depends on the device decoder and source image. Animated images become a single still if the platform decoder supplies one. Animation, original metadata and original encoded bytes are not retained.

The ViewModel processes one source at a time off the main thread as part of the existing editor operation. Save, capture and other editor mutations are blocked during the batch. A failed image leaves earlier imports in place and the next distinct image can still use any remaining capacity. Once capacity is reached, unopened distinct selections count as capacity skips. The result exposes import counts and failure reasons by one-based selection position. Source and prepared scratch files are deleted on completion, failure or cancellation. The final staged JPEG belongs to the editor session and no longer needs the URI grant.

The ViewModel retains the pending picker mode and blocks capture, save and attachment edits while waiting. Cancellation clears that gate without a message. The Activity consumes each import summary once through its lifecycle-aware state collector. It shows a brief message for success and a dismissible summary with reasons and counts if selections failed or were skipped. Imported photos share the same thumbnail strip as camera photos and are uploaded only by Save note. Rotation retains the ViewModel and active import. Process death or cache eviction can interrupt unsaved imports. No persistent URI grants or broad media permissions are requested.

## Full-screen photo viewer

The viewer opens an ordered snapshot of the editor's visible attachments. It uses `remote:<photoId>` and `local:<localId>` keys. Remote IDs remain decimal strings, and pending entries refer to the editor's existing private files, including uploads with an uncertain outcome. Remote entries marked for deletion are excluded. Viewing never queues an upload, changes editor state or removes an original file.

Remote bytes come from the authenticated plural endpoint. The loader decodes the bytes directly, so migrated metadata with an absent MIME type is supported. JPEG, PNG and WebP use the shared decoder and EXIF handling. It caps the displayed image at 2,048 pixels on the longest edge without upscaling. The sampled decode is limited to 2,560 pixels on the longest edge before orientation and display sizing. Downloads are capped at 5 MiB. The loader reads and decodes on an IO dispatcher, closes response bodies and removes scratch files even on failure or cancellation.

The viewer serialises loads and retains only the current decoded bitmap. Selection, retry and close cancel obsolete work, and cancelled results cannot replace the selected photo. Its observable state contains keys, position and load status. The selected key, editor session ID and bound note ID are the only saved values. A ViewModel survives configuration changes. If process death replaces the editor session, the viewer rejects the old selection. Missing files in a live session surface a recoverable load error.

The Activity-scoped viewer ViewModel uses the editor attachment session and an application-scoped account accessor. It checks the account, bearer session and bound note before a request, after loading and before returning a bitmap. The dialog revalidates access when it resumes and obtains the visible image through `bitmapFor(key)`. It clears the image on selection or access changes and releases its view references on close.

### Viewer interface and gestures

Tapping a visible thumbnail opens a full-screen DialogFragment at that exact stable key. The close button and system Back return to the same editor with its title, content and pending attachment changes intact. The editor operation gate rejects repeat opens and blocks camera, gallery, save and attachment mutations while the viewer is open. The dialog keeps controls inside system bar and display cut-out insets. It uses white status bar indicators in its own black window. The editor explicitly requests dark indicators against its fixed light background. Dismissal releases the operation lock and immediately refreshes the editor controls, including when the Activity has been recreated.

ViewPager2 renders a fixed snapshot of the editor collection. The selected key in the Activity-scoped ViewModel determines the page. Pager callbacks only select a different key, and the previous and next controls stop at the ends. Offscreen pages hold no full-size bitmap. Selection changes, view recycling, stopping and view destruction drop the view's bitmap references. Actual dismissal also clears the ViewModel's bitmap and cancels its request. The Activity-scoped ViewModel retains the selected key across rotation. The replacement dialog view restores that page and resets zoom to fit.

The image matrix fits the photo without cropping. Pinch scales around the gesture focal point between 1× and 4×. Double-tap toggles between fit and 2.5×. Panning is clamped to image bounds. The image intercepts multi-pointer gestures and dragging while zoomed, with paging available again at base scale. Previous and next controls work while zoomed. Changing pages resets image scale and translation.

Session preference changes and note-state changes revalidate access in the visible viewer. Signing out, replacing the authenticated session or changing the bound note clears the image. Saved state holds identifiers only. After process death the viewer shows a session error if it cannot recover its editing session. The underlying Retrofit call remains cancellable after headers arrive. Cancelling an obsolete load cancels the call, allowing a stalled socket read to exit while the shared loader closes the body and deletes the scratch file.

ViewPager2 is explicitly declared as `androidx.viewpager2:viewpager2:1.1.0` in the version catalogue. Gradle `dependencyInsight` confirmed 1.1.0 on both debug compile and runtime classpaths. The existing RecyclerView version remains 1.4.0. Zoom uses the Android framework gesture detectors.

### Pixel 7a manual results

All 47 photo viewer checks were reported as passed on the Pixel 7a using wireless debugging.

| Area | Passed |
| --- | ---: |
| Existing and pending photographs | 8/8 |
| Navigation | 6/6 |
| Zoom and gestures | 10/10 |
| Lifecycle and orientation | 9/9 |
| Saving and regression | 8/8 |
| Network error handling | 6/6 |
| Total | 47/47 |

The device opened the correct remote or pending photo, paged in both directions without wrapping, and handled pinch, double-tap and panning without accidental paging. Changing pages or rotating reset zoom. Physical rotation kept the selected photo, and backgrounding, resuming, Close and Android Back preserved the editor draft. Mixed remote and pending photos, pending deletion and Undo, saving and reopening, and test note deletion all worked.

### Network error evidence

The disconnected-device screenshot shows an editor metadata failure. The editor retains the note text, marks the count unavailable, disables Camera and Gallery, and offers Refresh attachments. Refresh uses the existing green action colour when enabled and the subdued colour when disabled. This screenshot does not exercise a failed individual download.

A selected photo download failure clears the previous image and offers Retry for that photo. Synthetic viewer tests verify the error, retry, rapid navigation, dismissal, body closure and scratch-file removal. A controlled streaming interceptor exercises Retrofit and OkHttp cancellation after headers arrive without opening a socket. Transport-level behaviour on a real stalled connection remains unverified. The new status bar contrast and refresh colours have automated coverage and await a physical-device recheck.

Image preparation remains limited to 1,024 pixels on the longest side at JPEG quality 80. The viewer can display stored images up to 2,048 pixels without upscaling during decoding.

## Regression results

The final viewer review passed `assembleDebug` and all 57 connected tests on the API 35 emulator only, with zero failures and zero skips. `testDebugUnitTest` completed with no JVM sources, and `git diff --check` passed. Three added tests cover enabled and disabled Refresh colours, actual Activity and DialogFragment recreation with synthetic pending photos, and cancellation of a controlled OkHttp stream. The recreation test verifies the exact selected photo, duplicate-dialog rejection, draft preservation, contrasting status bar settings and immediate restoration of Camera and Gallery on close.

The viewer UI passed `assembleDebug` and all 54 connected tests on the API 35 emulator only. The JVM test task had no sources. Seven added tests cover exact thumbnail selection, pager and button navigation, the counter and boundaries, loading and retry feedback, image reference clearing, the editor operation gate, and fit, zoom, panning and pointer changes. A retained-selection test recreates the dialog content with the same ViewModel. The stream tests use a synthetic response that blocks until `Call.cancel()`, covering rapid paging, closing during a read and scratch-file cleanup. The subsequent Pixel 7a pass is recorded above.

The viewer foundation debug build succeeded and all 47 connected tests passed on the API 35 emulator only. Seven new tests cover source ordering, large string IDs, navigation, local and streamed decoding, missing and invalid files, retry, cancellation and scratch cleanup, session restoration and isolation. The existing 40 tests also passed. The JVM test task had no sources.

The Photo Picker integration debug build succeeded and all 39 connected tests passed on the API 35 emulator. The four new tests exercise fake single and multiple picker results, cancellation and launch failure, camera and gallery coexistence, partial feedback, replay prevention, recreation and account changes during import. The existing layout tests now check both disabled colours and reduced-height viewports. The JVM test task had no sources. The system picker UI and end-to-end gallery saving remain manual checks.

The gallery preparation debug build and all 35 connected tests passed on the API 35 emulator. Five new tests cover JPEG, PNG and WebP, white transparency compositing, EXIF orientation, a source larger than the upload limit, rejection above 25 MiB, mixed results, capacity, duplicates, cancellation and staging failure. The camera regression tests continue to pass.

The preceding editor regression run passed all 30 connected tests on the API 35 emulator using synthetic data and fake API responses. The JVM test task had no sources. The new tests cover disabled camera colours, synthetic portrait and landscape viewports with and without keyboard insets, text-only edits, and recovery from a stale attachment limit error. The viewport tests measure layout geometry. The checklist below covers the remaining hands-on checks.

The landscape IME change passed the debug build and all 40 connected tests on the API 35 emulator only. The new test checks the `EditorInfo` sent by both fields, the default IME action mask and the single-line and multiline input modes. Existing viewport tests still cover Save and attachment controls under reduced height. The JVM test task had no sources.

## Physical device regression

The Google Pixel 7a passed all 32 gallery integration checks and all seven final physical-device regression checks. These confirmed the native Photo Picker, camera and gallery coexistence, cancellation, individual removal, saving and reopening, and access to migrated photos. Rotation preserved selection and preparation without replaying feedback. Selecting nine images with seven slots free imported seven and reported two skips.

Landscape keyboard behaviour was verified successfully on the Pixel 7a with the existing keyboard settings. The title and multiline content fields request `IME_FLAG_NO_FULLSCREEN` through `android:imeOptions="flagNoFullscreen"`. Existing input types, IME action defaults, `adjustResize`, edge-to-edge insets and editor scrolling are preserved. Other keyboards may ignore this preference. See the [Android EditorInfo reference](https://developer.android.com/reference/android/view/inputmethod/EditorInfo#IME_FLAG_NO_FULLSCREEN).

Camera captures remain app-private, so an empty emulator Photo Picker is expected unless synthetic media has been added to the emulator's shared library.

## Manual emulator checklist

Use synthetic device photos and a fake or isolated API.

- Open Gallery with two or more free slots. Check that the system picker shows images, select several, and confirm the count and thumbnails change before Save. Repeat with one free slot and verify single selection. Try more images than the remaining capacity and verify the skip count.
- Cancel with Back and confirm the original thumbnails remain and both actions are available. Rotate while the picker is open and again during preparation. Check that each selection imports once and that dismissed feedback stays dismissed.
- Combine a gallery import with a camera capture. Remove a pending image, save, reopen the note, and verify that the expected attachments persisted. Check Camera and Gallery colours and layout at capacity, on a narrow portrait screen, and in landscape with the keyboard open.
- Where available, repeat through the system document-picker fallback and try an inaccessible, invalid or oversized image alongside a valid photo. Confirm the valid image remains staged and the summary explains failures.

Use synthetic accounts and a fake or isolated backend. The checked-in production URL is unchanged.

- Open a new note. Check the empty attachment row and `0/10`. Take two photos, cancel a third capture, and verify that the two thumbnails and count remain correct.
- Rotate with the camera open, after returning, and while saving. Verify the capture appears once, text stays in place, and the same save completes.
- Open a note with migrated photos. Verify ordered previews, remove one, undo it, then save an individual removal. Open with a different account and verify inaccessible content is hidden.
- Reach `10/10`. Verify both action labels and icons are subdued and the limit message appears. Mark one remote attachment for deletion and verify the green enabled state returns. Add a replacement and confirm Undo cannot exceed ten.
- Simulate a partial save and a lost upload response. Check that the editor stays open, shows what completed, and offers remove or confirmed retry for the uncertain upload. Simulate a lost note creation response and confirm that the editor blocks a second creation attempt.
- Use both Back controls with text-only changes and with pending photos. Check that the discard prompt uses green actions and confirmed server changes remain. Verify Remove, Undo, Retry and Save are reachable in portrait and landscape with the keyboard open. Check dictation on a physical device.

Portuguese voice dictation was verified on the Pixel 7a. The editor continues to request European Portuguese (`pt-PT`) through the existing microphone permission flow.

The session cache is not an offline queue. Process death or cache eviction can lose unsaved photos, and metadata refresh alone cannot associate a remote attachment with an uncertain upload.
