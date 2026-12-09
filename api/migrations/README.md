# QuickNote database migrations

`001_note_photos.sql` expects the existing QuickNote schema, including the two legacy photo columns. Server startup does not run this migration. Apply it separately after the new API endpoints have been reviewed and the cutover has been coordinated.

The migration copies one attachment at position zero for every note with photo bytes. It preserves the bytes and the original MIME value, including NULL. The legacy schema has no attachment timestamp. The import uses the note's `updated_at`, then `created_at`, then the migration transaction time. Both legacy columns and all user and note data remain in place.

The unique constraint on `(note_id, sort_order)` also supplies an index for ordered attachment reads and cascading deletes. The migration records its version in `schema_migrations` in the same transaction as the schema change and backfill. Keep that record for later runs, including after an imported photo is deleted.

The backfill copies a snapshot of the legacy photos and temporarily requires storage for both copies. Coordinate the first run with the switch away from writes to the legacy columns. The version record makes subsequent runs skip the backfill, so writes after the snapshot need separate handling during cutover.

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
