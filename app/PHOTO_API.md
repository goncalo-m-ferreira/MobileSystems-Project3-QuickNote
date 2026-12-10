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

An uncertain upload remains pending while the remote list is refreshed. Counts are conservative until the pending entry is resolved. If the photo is already present, remove its pending entry. The retry dialog explains the duplicate risk and explicit approval refreshes metadata before clearing the replay block. A separate Save sends the file. Leaving the editor discards local pending changes after confirmation. Confirmed server mutations remain in effect.

## Manual emulator checklist

Use synthetic accounts and a fake or isolated backend. The checked-in production URL is unchanged.

- Open a new note. Check the empty attachment row and `0/10`. Take two photos, cancel a third capture, and verify that the two thumbnails and count remain correct.
- Rotate with the camera open, after returning, and while saving. Verify the capture appears once, text stays in place, and the same save completes.
- Open a note with migrated photos. Verify ordered previews, remove one, undo it, then save an individual removal. Open with a different account and verify inaccessible content is hidden.
- Reach `10/10`. Verify Add photo is disabled. Mark one remote attachment for deletion, add a replacement, and confirm Undo cannot exceed ten.
- Simulate a partial save and a lost upload response. Check that the editor stays open, shows what completed, and offers remove or confirmed retry for the uncertain upload. Simulate a lost note creation response and confirm that the editor blocks a second creation attempt.
- Use both Back controls with pending changes. Check the discard prompt and verify confirmed server changes remain. Smoke-test dictation, empty-text validation, note deletion, and small landscape screens with the keyboard open.

The session cache is not an offline queue. Process death or cache eviction can lose unsaved photos, and metadata refresh alone cannot associate a remote attachment with an uncertain upload.
