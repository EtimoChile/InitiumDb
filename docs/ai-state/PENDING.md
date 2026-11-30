# Pending

States: `OPEN`, `IN_PROGRESS`, `DEFERRED`, `FUTURE`. Remove when resolved.

| ID | Status | Pending | Owner artifact | Next action |
|---|---|---|---|---|
| PEND-023 | OPEN | Implement DEC-027: `tables[].sql` removed in favor of `where` (all columns, ordered by key, same query on both sides); optional `key` (defaults to the primary key) and `delete: true`, for tables with or without a primary key, applied by an ordered merge with batched DML by `ROWID`/`ctid` and LOBs compared in SQL; lifts the rejection of DEC-023 and of `idb-prepare` for tables without a primary key that declare a key | `core/QueriesConfig`, `CaptureService`, `PrepareService`, `ProjectInitializer`, engine contract and `db/<engine>` (key order, merge operation), `README.md`, `examples/`, tests | Implement in steps: queries file format (`where`, `key`, `delete`; `sql` rejected) with capture ordered by key, examples and template migrated; per-engine key order with its integration contract test; the merge operation (updates and inserts, guarded LOB updates, then deferred deletes); README and the changelog line in DEC-027 |
