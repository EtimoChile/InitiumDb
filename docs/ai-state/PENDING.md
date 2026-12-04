# Pending

States: `OPEN`, `IN_PROGRESS`, `DEFERRED`, `FUTURE`. Remove when resolved.

| ID | Status | Pending | Owner artifact | Next action |
|---|---|---|---|---|
| PEND-025 | FUTURE | Merge by key compares dataset and target in Java (`KeyOrder`), reading the whole target scope over a second connection. An optimization for large tables: merge each batch in the database instead, without a staging table. | `db/DatasetOperation.java`, `db/KeyOrder.java`, DEC-027 | Per batch, upsert the rows and delete the target rows of the scope whose key lies in (previous batch's last key, this batch's last key] and is not in the batch; return the unprocessed trailing group of equal keys to start the next batch; delete the rest after the last key. Compare with the same per-engine expressions as the `ORDER BY` (`keyOrderExpression`), applied to the column and to the bound value, `NULL` last; a composite key is compared level by level (`k1 > a`, then `k1 = a AND k2 > b`). Check that each batch is in order in SQL (for example `LAG`, and the first row against the last key), since the Java comparator no longer does. Defer deletes by rereading the dataset file. Still open: the batch as a table per engine, rows sharing a key, unchanged/updated counts. Worth it only if reading the target is slow on large tables. |
