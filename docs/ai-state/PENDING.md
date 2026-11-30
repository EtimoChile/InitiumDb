# Pending

States: `OPEN`, `IN_PROGRESS`, `DEFERRED`, `FUTURE`. Remove when resolved.

| ID | Status | Pending | Owner artifact | Next action |
|---|---|---|---|---|
| PEND-023 | FUTURE | Support tables without a primary key (logs, audit, link tables): key columns declared per table in `<ALIAS>.queries.yml` (DBUnit primary key filter), or an insert-only apply after the pre hook deletes the case's rows. Lifts the rejection of DEC-023 (capture) and of `idb-prepare` for the tables that use it | `CaptureService`, `PrepareService`, `BatchedUpsertOperation`, `README.md` | Decide from real usage |
