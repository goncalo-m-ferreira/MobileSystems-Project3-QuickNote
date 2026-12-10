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

The editor currently uses one temporary camera file in `cacheDir`, holds the resized JPEG in memory until save, and fetches the existing photo on demand. The Room note entity stores no attachment metadata or bytes. If download caching is added, scope it by account, remote note ID and photo ID, and invalidate cached bytes when the attachment is removed or replaced.

## Connect the attachment state to the editor

1. Obtain one `NoteAttachmentViewModel` from the Activity's `ViewModelProvider` for the current editing session. Pass the canonical account email, the existing remote note ID if available, `ApiClient.apiService`, and the application cache directory. Use a new ViewModel for a different account or note. Observe its state with the Activity lifecycle and run attachment operations in `viewModelScope` to survive configuration changes. Pass the current account and bearer header from the same session for each network operation.
2. Load metadata for existing notes before staging new files. Prepare each camera image as a file, then pass that file and its MIME type to the state holder. The stage copy belongs to the ViewModel's private cache directory. Keep using the camera's specific FileProvider URI and avoid exposing staged files. Display remote entries in server order and pending entries in add order. Use the effective count for capacity, and prompt the user to remove a pending addition if undoing a deletion would exceed ten.
3. For a new note, create the note first. Immediately retain its returned remote ID in the editor and persist the note mapping in Room using `ApiNoteMapper` and the existing DAO. Bind the ID to the attachment ViewModel before synchronising. Retry the attachment operation against that same ID even when the first attachment save fails. An attachment failure must never send the editor back through note creation.
4. Save deletions before additions. The ViewModel records confirmed effects as each response arrives and stops at the first unresolved operation. Disable overlapping edits and saves while busy. Keep the editor open for partial results and report how many operations were confirmed. Treat a failed refresh or metadata load separately from a confirmed mutation. Use the API status guide above for unresolved operations.
5. For an uncertain upload, show the refreshed remote list beside the retained pending file. A timeout, server error, missing success body or cancellation can occur after the server saves a photo. A refresh does not prove which attachment came from this request. The ViewModel blocks replay until the user resolves the uncertainty. If a user confirms the item is already present, remove its pending entry. If the user explicitly accepts the duplicate risk, call `approveUncertainUploadRetry` for the staged entry. It refreshes metadata and clears the replay block only on a successful refresh. A separate Save then sends the file. Removing or discarding a pending entry changes local state only.
6. After confirmed mutations, including a partial save, refresh the note from the API and update the matching Room row by preserving its local ID and owner. Attachments change the server note's `updated_at`. Refresh attachment metadata as needed and keep the unresolved local work. Finishing the editing session clears its cache. Offer explicit discard before finishing a session with unresolved work.

Pending files survive configuration changes with the ViewModel. Confirmed uploads and explicit removal delete their stage copies, and clearing the ViewModel deletes its session directory. System cache eviction or process death can interrupt recovery. This stage is for the current editor session, with no persistent queue or Room schema change.
