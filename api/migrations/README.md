# QuickNote database migrations

`001_note_photos.sql` expects the existing QuickNote schema, including the two legacy photo columns. Server startup does not run this migration. Apply it separately after the new API endpoints have been reviewed and the cutover has been coordinated.

The migration copies one attachment at position zero for every note with photo bytes. It preserves the bytes and the original MIME value, including NULL. The legacy schema has no attachment timestamp. The import uses the note's `updated_at`, then `created_at`, then the migration transaction time. Both legacy columns and all user and note data remain in place.

The unique constraint on `(note_id, sort_order)` also supplies an index for ordered attachment reads and cascading deletes. The migration records its version in `schema_migrations` in the same transaction as the schema change and backfill. Keep that record for later runs, including after an imported photo is deleted.

## API cutover

The backfill copies a snapshot of the legacy photos and requires space for both copies. Before sending traffic to the new API, confirm the legacy schema is present and the migration role can create the new tables and read the legacy photos. The API role needs access to read and write `note_photos`.

1. Pause note and photo mutations handled by the old API, and drain in-flight requests so the backfill sees the final legacy data.
2. Run `001_note_photos.sql` manually with an SQL client configured to stop on errors. Verify the `001_note_photos` entry in `schema_migrations` and compare the number of legacy photos with the number of imported attachments before reopening writes.
3. Switch all API instances to the new version before resuming note and photo mutations. Smoke-test plural listing and singular retrieval on an existing attachment. Both APIs now use `note_photos` for all photo operations.

Keep the migration record. Replaying the migration skips the backfill, so it cannot reconcile legacy writes made after the snapshot. Once the new API accepts writes, rolling back to a version that uses the legacy columns requires an explicit data reconciliation plan. A legacy column can represent only one attachment per note.

Upload validation checks the declared MIME type against file signatures and basic container structure. It does not decode image pixels. Migrated bytes remain available even if their format cannot be detected, in which case downloads use `application/octet-stream`.

## Test on disposable PostgreSQL

From the repository root, run the following PowerShell commands with Docker running. The container uses synthetic fixtures, publishes no ports, and has no network access at runtime.

```powershell
$quickNoteApi = (Resolve-Path ./api).Path
$quickNotePg = docker --context desktop-linux run --detach --rm --network none `
  --env POSTGRES_HOST_AUTH_METHOD=trust `
  --env POSTGRES_DB=quicknote_migration_test `
  --mount "type=bind,source=$quickNoteApi/migrations,target=/quicknote-api/migrations,readonly" `
  --mount "type=bind,source=$quickNoteApi/test,target=/quicknote-api/test,readonly" postgres:16
if ($LASTEXITCODE -ne 0) { throw 'Could not start disposable PostgreSQL' }
try {
    for ($attempt = 0; $attempt -lt 30; $attempt++) {
        docker --context desktop-linux exec $quickNotePg pg_isready -q -h 127.0.0.1
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Seconds 1
    }
    docker --context desktop-linux exec $quickNotePg psql -X -h 127.0.0.1 -U postgres `
      -d quicknote_migration_test -f /quicknote-api/test/note_photos_migration.sql
    if ($LASTEXITCODE -ne 0) { throw 'Migration tests failed' }
} finally {
    docker --context desktop-linux stop $quickNotePg
}
```

The test checks legacy row preservation, byte-for-byte import, nullable MIME values, timestamp fallbacks, repeated execution, direct attachment deletion, and cascading deletion of multiple attachments.

## Test the photo model and API

Install the API's existing dependencies, then run the following from the repository root. Each suite uses a fresh database in the container. The endpoint suite starts its own Express server on an ephemeral loopback port.

```powershell
$quickNotePg = docker --context desktop-linux run --detach --rm --publish '127.0.0.1::5432' --env POSTGRES_PASSWORD=quicknote_test --env POSTGRES_DB=quicknote_photo_model_test postgres:16
if ($LASTEXITCODE -ne 0) { throw 'Could not start disposable PostgreSQL' }
try {
    for ($attempt = 0; $attempt -lt 30; $attempt++) {
        docker --context desktop-linux exec $quickNotePg pg_isready -q -h 127.0.0.1
        if ($LASTEXITCODE -eq 0) { break }
        Start-Sleep -Seconds 1
    }
    $quickNoteBinding = docker --context desktop-linux port $quickNotePg 5432/tcp
    if ($quickNoteBinding -notmatch '^127\.0\.0\.1:(\d+)$') { throw 'Expected a loopback-only PostgreSQL port' }
    $env:QUICKNOTE_TEST_PG_PORT = $Matches[1]
    docker --context desktop-linux exec $quickNotePg createdb -U postgres quicknote_photo_api_test
    if ($LASTEXITCODE -ne 0) { throw 'Could not create API test database' }
    node --test api/test/notePhotoModel.test.js api/test/notePhotoRoutes.test.js
    if ($LASTEXITCODE -ne 0) { throw 'Photo integration tests failed' }
} finally {
    Remove-Item Env:QUICKNOTE_TEST_PG_PORT -ErrorAction SilentlyContinue
    docker --context desktop-linux stop $quickNotePg
}
```
