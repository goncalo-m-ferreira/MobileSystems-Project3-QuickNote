# QuickNote database migrations

`001_note_photos.sql` expects the existing QuickNote schema, including the two legacy photo columns. The API checks for the migration record and attachment columns before listening. Apply the migration manually.

The migration copies one attachment at position zero for every note with photo bytes. It preserves the bytes and the original MIME value, including NULL. The legacy schema has no attachment timestamp. The import uses the note's `updated_at`, then `created_at`, then the migration transaction time. Both legacy columns and all user and note data remain in place.

The unique constraint on `(note_id, sort_order)` also supplies an index for ordered attachment reads and cascading deletes. The migration records its version in `schema_migrations` in the same transaction as the schema change and backfill. Keep that record for later runs, including after an imported photo is deleted.

## API cutover

1. Schedule a write outage. Confirm the legacy tables are present and there is space for the legacy and imported copies. The migration role needs to read legacy data and create the new tables. The API role needs to read `schema_migrations` and read and write `note_photos`.
2. Block writes to the old API, drain in-flight requests, and stop all old API instances and jobs that can write legacy photos. Disable automatic restart or fallback to the old release. Keep them stopped throughout migration and cutover.
3. Take a current, restorable production backup while writes are paused. Record user and note counts, the count of notes with a legacy photo, and representative records to verify after migration.
4. Run `001_note_photos.sql` manually with stop-on-error enabled. Verify the migration record, compare user and note counts and samples against the baseline, and run the byte comparison below. Both attachment counts must match the recorded legacy photo count, and `mismatches` must be zero.
5. Deploy the new API while the old version stays offline. Verify startup and `GET /health`, then smoke-test login, profile and note reads, singular download of a migrated photo, and plural listing. Before reopening writes, confirm all traffic will go to the new version. On a disposable smoke-test note, verify singular upload and deletion, plural upload and deletion, and unauthorized access handling.
6. If rollback is needed before new writes, keep traffic paused and restore the verified pre-cutover state before re-enabling the old API. After new writes, prefer a fix on the new version. Any rollback to the old version requires a fresh backup and explicit reconciliation of added, replaced, and deleted attachments. The old schema can hold only one photo per note.

Run this comparison in the migration session after commit and before reopening writes.

```sql
SELECT
  (SELECT count(*) FROM notes WHERE photo IS NOT NULL) AS legacy_photos,
  (SELECT count(*) FROM note_photos) AS imported_photos,
  count(*) FILTER (
    WHERE p.id IS NULL
      OR p.photo IS DISTINCT FROM n.photo
      OR p.mime_type IS DISTINCT FROM n.photo_mime_type
  ) AS mismatches
FROM notes n
LEFT JOIN note_photos p ON p.note_id = n.id AND p.sort_order = 0
WHERE n.photo IS NOT NULL;
```

Keep the migration record. A rerun skips the backfill and cannot reconcile legacy writes after the snapshot.

Upload validation checks signatures and basic container structure. It does not guarantee complete image decodability. Migrated bytes remain available even if the format cannot be detected, in which case downloads use `application/octet-stream`.

## Note location migration

`002_note_location.sql` requires the completed `001_note_photos` migration. It adds three nullable columns to `notes` without rewriting note values or adding a table or index.

| Column | Type | Rule |
| --- | --- | --- |
| `latitude` | `DOUBLE PRECISION` | Finite and between −90 and 90 inclusive |
| `longitude` | `DOUBLE PRECISION` | Finite and between −180 and 180 inclusive |
| `location_address` | `VARCHAR(500)` | Optional, with at least one non-whitespace character when supplied |

The `notes_location_check` constraint accepts either two valid coordinates with an optional address or three NULL values. The inclusive range checks reject NaN and infinity. Explicit NULL checks reject a partial pair. Zero coordinates and Unicode addresses are valid.

The migration takes the same transaction-level advisory lock as 001. It records `002_note_location` only after the columns and constraint have been added successfully. A failed migration rolls back its changes. A rerun verifies that the tracked schema has the expected nullable column types and a validated named constraint. It preserves existing location values. Unexpected conflicts or missing schema objects require investigation before retrying. All pre-existing notes start with NULL location columns. User and note IDs, timestamps, legacy photo columns, attachment rows and relationships are preserved.

### Note REST API contract

Send `Authorization: Bearer <token>` on every request. Writes use `Content-Type: application/json`. Location is part of the existing note endpoints.

| Endpoint | Success response |
| --- | --- |
| `GET /notes` | `200` with `{ "notes": [...] }` for the authenticated user |
| `GET /notes/:id` | `200` with `{ "note": {...} }` |
| `POST /notes` | `201` with `{ "message": "Note created successfully.", "note": {...} }` |
| `PUT /notes/:id` | `200` with `{ "message": "Note updated successfully.", "note": {...} }` |
| `DELETE /notes/:id` | `200` with `{ "message": "Note deleted successfully." }` |

Each note keeps its existing fields and includes `"location": null` or an object with numeric `latitude` and `longitude` and a string or null `address`. The database storage columns and attachment bytes stay out of note responses.

| Request value | Create | Update |
| --- | --- | --- |
| `location` omitted | No location | Preserve current location |
| `"location": null` | No location | Clear all three fields |
| Valid location object | Save location | Replace location |
| Invalid location object | HTTP 400 | HTTP 400 |

Both writes require a non-blank title of at most 255 characters after trimming and non-blank content. Send both fields on every PUT, including to remove a location. Omitting `address` from a supplied location object stores null, including when replacing a previously saved address.

**Create with a location using `POST /notes`**

```json
{"title":"Trip","content":"Meet at the station","location":{"latitude":52.2297,"longitude":21.0122,"address":"Warsaw, Poland"}}
```

**Replace the coordinates using `PUT /notes/42`**

```json
{"title":"Trip","content":"Updated meeting point","location":{"latitude":52.23,"longitude":21.01}}
```

**Remove the location using `PUT /notes/42`**

```json
{"title":"Trip","content":"Meeting point to be arranged","location":null}
```

**Update from an older client using `PUT /notes/42`**

```json
{"title":"Trip","content":"Text-only edit"}
```

**Example `201` response**

```json
{
  "message": "Note created successfully.",
  "note": {
    "id": 42,
    "user_id": 1,
    "title": "Trip",
    "content": "Meet at the station",
    "created_at": "2026-01-01T10:00:00.000Z",
    "updated_at": "2026-01-01T10:00:00.000Z",
    "location": { "latitude": 52.2297, "longitude": 21.0122, "address": "Warsaw, Poland" }
  }
}
```

**Example `400` response**

```json
{"error":"Latitude must be a finite number between -90 and 90."}
```

A missing JWT returns `401`. An invalid or expired JWT returns `403`. An existing note owned by another user returns `403` on note reads, updates and deletions. The photo endpoints continue concealing cross-owner resources with `404`. A syntactically valid but nonexistent note returns `404`, including if it disappears before a write completes. Note IDs must be positive decimal integers from `1` to `2147483647` without leading zeroes, signs, whitespace or other characters. Invalid IDs and malformed JSON return `400`. Unexpected note errors return a generic `500` and log the failed operation without submitted values.

### Location model and validation

`validateNoteLocation` preserves `undefined` and `null` as distinct values. For objects, it requires finite numeric coordinates in range and normalises an omitted address to null. Addresses use migration 002's exact Unicode whitespace set. The validator rejects empty or whitespace-only addresses, NUL characters, unpaired UTF-16 surrogates and strings longer than 500 Unicode code points. A supplementary character counts once. Valid address text, including leading and trailing spaces, is preserved. Invalid values raise `NoteLocationValidationError` with code `INVALID_NOTE_LOCATION` and messages that omit submitted values.

`NoteModel` returns the nested `location` field, including for notes created before migration 002. It preserves the existing response fields and keeps the storage columns private. Creation and update store text and location together in one parameterised statement. An update that omits location leaves those columns out of the statement, so a concurrent text edit cannot overwrite a location update. The existing ownership filters and photo behaviour are preserved.

The controller passes the supplied location directly to the model and maps only `NoteLocationValidationError` to HTTP 400. Additional properties inside a location object are ignored. The model persists and returns only `latitude`, `longitude` and `address` from that object. Older clients can keep sending text-only requests, and their updates preserve any saved location.

### Production prerequisites

Confirm a current restorable database backup, the 001 migration record, the attachment table and a role authorised to alter `notes` and write the tracking record. Schedule the manual run for a low-traffic window because the table alteration and constraint validation can briefly block note traffic. Run the migration using `psql -X -v ON_ERROR_STOP=1`, then verify both migration records and the new schema, compare existing user, note and photo data, and smoke-test the current API. The API startup check still requires only migration 001, although the note model needs migration 002. Apply and verify 002 before using the location endpoints locally. Production rollout remains pending the Task 4 startup guard and final backend review. An API rollback can leave the additive columns in place to preserve any saved locations.

## Test on disposable PostgreSQL

From the repository root, run these PowerShell commands with Docker Desktop running and `postgres:18` already available locally. Both suites run against separate clean databases in a single disposable container with read-only mounts, no external network and no published ports.

```powershell
$quickNoteApi = (Resolve-Path ./api).Path
$quickNotePg = docker --context desktop-linux run --detach --rm --pull never --network none --env POSTGRES_HOST_AUTH_METHOD=trust --env POSTGRES_DB=quicknote_photo_migration_test --mount "type=bind,source=$quickNoteApi/migrations,target=/quicknote-api/migrations,readonly" --mount "type=bind,source=$quickNoteApi/test,target=/quicknote-api/test,readonly" postgres:18
if ($LASTEXITCODE -ne 0) { throw 'Could not start disposable PostgreSQL' }
try {
    for ($attempt = 0; $attempt -lt 30; $attempt++) {
        docker --context desktop-linux exec $quickNotePg pg_isready -q -h 127.0.0.1
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Seconds 1
    }
    docker --context desktop-linux exec $quickNotePg psql -X -v ON_ERROR_STOP=1 -h 127.0.0.1 -U postgres -d quicknote_photo_migration_test -c 'SHOW server_version'
    if ($LASTEXITCODE -ne 0) { throw 'Could not query disposable PostgreSQL' }
    docker --context desktop-linux exec $quickNotePg createdb -h 127.0.0.1 -U postgres quicknote_location_migration_test
    if ($LASTEXITCODE -ne 0) { throw 'Could not create the location test database' }
    docker --context desktop-linux exec --workdir /quicknote-api/test $quickNotePg psql -X -v ON_ERROR_STOP=1 -h 127.0.0.1 -U postgres -d quicknote_photo_migration_test -f note_photos_migration.sql
    $photoResult = $LASTEXITCODE
    docker --context desktop-linux exec --workdir /quicknote-api/test $quickNotePg psql -X -v ON_ERROR_STOP=1 -h 127.0.0.1 -U postgres -d quicknote_location_migration_test -f note_location_migration.sql
    $locationResult = $LASTEXITCODE
    if ($photoResult -ne 0 -or $locationResult -ne 0) { throw "Migration test exit codes: photo=$photoResult location=$locationResult" }
} finally {
    docker --context desktop-linux stop $quickNotePg
}
```

The photo suite checks legacy row preservation, byte-for-byte import, nullable MIME values, timestamp fallbacks, repeated execution, direct attachment deletion and cascading deletion. The location suite checks preservation, valid and invalid locations, repeated execution, the prerequisite and transaction rollback. Its two deliberate migration failures print errors while the suite itself must exit successfully.

Both unchanged SQL suites passed again during Task 3 on local PostgreSQL 18.7 using Docker Desktop and the `desktop-linux` context. The photo suite and the location suite each exited with status 0. The location prerequisites and rollback checks observed the two expected SQL failures. The container was removed after the runs.

## Test the backend

Install the API's existing dependencies, then run the following PowerShell commands from the repository root. The validation suite runs without database access. Each integration suite uses a fresh database and the explicit test port below. The photo and location route suites mount the production note routes in local Express servers bound to loopback. The server regression suite launches the server entry point from an empty temporary directory and sets `QUICKNOTE_BIND_HOST=127.0.0.1`. Leaving `QUICKNOTE_BIND_HOST` unset preserves the existing runtime bind behaviour.

```powershell
$quickNotePg = docker --context desktop-linux run --detach --rm --pull never --publish '127.0.0.1::5432' --env POSTGRES_PASSWORD=quicknote_test --env POSTGRES_DB=quicknote_photo_model_test postgres:18
if ($LASTEXITCODE -ne 0) { throw 'Could not start disposable PostgreSQL' }
try {
    for ($attempt = 0; $attempt -lt 30; $attempt++) {
        docker --context desktop-linux exec $quickNotePg pg_isready -q -h 127.0.0.1
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Seconds 1
    }
    $quickNoteBinding = docker --context desktop-linux port $quickNotePg 5432/tcp
    if ($LASTEXITCODE -ne 0 -or $quickNoteBinding -notmatch '^127\.0\.0\.1:(\d+)$') { throw 'Expected a loopback-only PostgreSQL port' }
    $env:QUICKNOTE_TEST_PG_PORT = $Matches[1]
    Write-Output "Verified PostgreSQL binding $quickNoteBinding"
    docker --context desktop-linux exec $quickNotePg postgres --version
    foreach ($quickNoteDatabase in @('quicknote_photo_api_test', 'quicknote_server_test', 'quicknote_location_model_test', 'quicknote_location_api_test')) {
        docker --context desktop-linux exec $quickNotePg createdb -h 127.0.0.1 -U postgres $quickNoteDatabase
        if ($LASTEXITCODE -ne 0) { throw "Could not create disposable database $quickNoteDatabase" }
    }
    node --test api/test/noteLocation.test.js api/test/noteLocationModel.test.js api/test/noteLocationRoutes.test.js api/test/notePhotoModel.test.js api/test/notePhotoRoutes.test.js api/test/serverRegression.test.js
    if ($LASTEXITCODE -ne 0) { throw 'Node.js tests failed' }
} finally {
    Remove-Item Env:QUICKNOTE_TEST_PG_PORT -ErrorAction SilentlyContinue
    docker --context desktop-linux stop $quickNotePg
    $quickNoteRemaining = docker --context desktop-linux ps -a --filter "id=$quickNotePg" --format '{{.ID}}'
    if ($LASTEXITCODE -ne 0 -or $quickNoteRemaining) { throw 'Could not verify container removal' }
    Write-Output 'Disposable Node.js test container removed.'
}
```

Task 3 verification on PostgreSQL 18.7 and Node.js 24.11.1 passed all 41 Node.js tests with zero failures, cancellations or skips. This includes seven validation, six location model, ten location route, four photo model, eight photo route and six actual-server regression tests. The restart test confirmed that the saved location and new attachment survived, the deleted migrated attachment stayed deleted and the health endpoint responded. The PostgreSQL port was verified as loopback-only, and the disposable Node.js test container was removed.
