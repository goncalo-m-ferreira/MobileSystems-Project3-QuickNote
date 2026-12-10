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
| Network exceptions, `5xx` | Preserve pending state and offer retry. Refresh the list before retrying an upload with an uncertain result, since the original upload may already have succeeded. Let coroutine cancellation propagate. |

The editor currently uses one temporary camera file in `cacheDir`, holds the resized JPEG in memory until save, and fetches the existing photo on demand. The Room note entity stores no attachment metadata or bytes. For multiple attachments, stage each pending photo in a separate app-private file, fetch metadata first, and stream images as needed. If local caching is added, scope it by account, remote note ID and photo ID. Invalidate cached bytes when the attachment is removed or replaced, and keep Room unchanged unless offline attachment persistence is needed.
