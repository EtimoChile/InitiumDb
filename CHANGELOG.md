# Changelog

## Unreleased

## 0.8.0 - 2026-12-11

- Breaking: the `credential` concept is removed. Variables are now `IDB_<ENV>_<ALIAS>_ENGINE`/`URL`/`USER`/`PASSWORD` (was `IDB_<ALIAS>_*` and `IDB_CREDENTIAL_<NAME>`), the secrets file is keyed by database alias, the `credential` field of the environment file is rejected, environment names are lower-case letters and digits, and `CredentialProvider` is replaced by `PasswordProvider`. To migrate, rename the variables, remove `credential` and add a secrets entry for each alias that shared one.
- Breaking: `tables[].sql` is removed from `<ALIAS>.queries.yml` and replaced by an optional `where` condition; InitiumDb selects every column and orders the rows by key. A file that still has `sql` fails naming the table. To migrate, keep only the condition: `sql: SELECT * FROM CUSTOMER WHERE CUSTOMER_ID IN (1001, 1002)` becomes `where: CUSTOMER_ID IN (1001, 1002)`, and a table captured whole needs neither. Column lists, joins and `ORDER BY` have no replacement; a condition on another table is written as a subquery.
- Tables without a primary key are supported: declare the columns that identify their rows as `key` (only those; a table with a primary key is identified by it, and declaring a `key` on one fails), and the `key` must include every identity column. With `delete: true`, `idb-prepare` also deletes the rows of the table's `where` scope that the dataset does not hold. Tables with `key` or `delete` are merged by key: rows equal to the dataset are not written, LOBs only when they differ; the rows to delete go in the same pass, or after every table in reverse table order while another table of the case references the table without `ON DELETE CASCADE`. Neither the dataset nor the target is held in memory, so the rows of a merged table must be in the dataset in key order, as `idb-capture` writes them. The output says which tables were merged.
- Tables in `<ALIAS>.queries.yml` accept an optional `hint`, the text of an optimizer hint that InitiumDb places after `SELECT` when capturing and when reading the target of a table merged by key, restoring hints lost with the removal of `sql` (Oracle; PostgreSQL with `pg_hint_plan`).
- Tables of other schemas of the same database can join a case through an Oracle synonym or a PostgreSQL `search_path` listing several schemas; a foreign key from such a table now holds back the deletes of its parent, and only foreign keys the database enforces after the pre hook (an enabled Oracle constraint, a PostgreSQL trigger that fires in the session) do so.
- `idb-capture` accepts table and column names that are not valid XML names (spaces, symbols, a leading digit) and stores them encoded in the dataset (`"Full Name"` as `Full_x0020_Name`), listing them in the `idb-encoded` attribute of `<dataset>`; `idb-prepare` decodes them. Previously the capture failed.
- `idb-capture` accepts text holding control characters that XML 1.0 forbids (for example `CHR(1)` or `ESC`) and stores them escaped in the dataset (`_x0001_`), listing their columns in the `idb-encoded-values` attribute of `<dataset>`; `idb-prepare` restores them. Previously the capture failed.
- DBUnit is upgraded to 3.5.3 (and `slf4j-nop` to 2.0.18): characters outside the Basic Multilingual Plane, such as emoji, are now written to the dataset as UTF-8 instead of as a character reference (datasets captured earlier are still read), and the distribution's `lib/` no longer carries JUnit Platform jars.

## 0.7.0 - 2026-11-28

- SQL hooks gain variables: `-- idb:set <query>` reads one row, and later statements use its columns as bind variables (`:name`), typed SQL literals (`${name}`) or identifiers (`$${name}`), for example to restart an Oracle sequence after the dataset's keys are applied.
- `idb-prepare` commits the dataset in batches (every 500 rows with the optimized apply, every table with DBUnit `REFRESH`) instead of one transaction per alias, so large datasets no longer hold locks, Oracle undo or PostgreSQL's vacuum horizon until they finish. A failure keeps the batches already committed; re-running `idb-prepare` completes the case. Deferred constraints are checked at each commit.
- `idb-capture` fails, naming the table, when a configured table has no primary key or is not a table of the schema, instead of writing a dataset that `idb-prepare` cannot apply; the previous dataset is kept.
- README documents how to add other credential sources (a corporate vault, a CI/CD secret store) as credential providers; see `DEVELOPMENT.md`.

## 0.6.1 - 2026-11-27

- Fix: on Oracle, when `idb-prepare` fails on a row of the optimized apply (for example a child row declared before its parent, `ORA-02291`), the error now names the table as well as the database's reason.
- The shipped `examples/postgresql` and `examples/oracle` are run end to end against disposable containers, and the dataset table order and metadata requirements (foreign-key chains, self references, cycles, composite keys, tables without key, grants-only users) are verified on both engines and both apply paths.

## 0.6.0 - 2026-11-26

- Fix: timestamps without time zone (PostgreSQL `timestamp`, Oracle `DATE` and `TIMESTAMP`) no longer shift by an hour when they fall in a daylight-saving gap of the machine's time zone.
- Fix: text with emoji or other characters outside the Basic Multilingual Plane is captured correctly; text with control characters XML 1.0 forbids now fails the capture naming the table, column and row, instead of writing a dataset that cannot be prepared.
- Fix: `idb-prepare` no longer fails on large text values full of characters such as `&`, `<` or `"`. A dataset that declares XML entities (`<!ENTITY>`) is now rejected.
- Fix: `NaN`, infinities and `-0.0` round-trip; Oracle `BINARY_DOUBLE` accepts its whole range and `FLOAT` keeps all its digits; PostgreSQL `json`, `jsonb`, arrays, enums, `interval`, `inet` and `cidr` columns are captured and applied.
- Fix: tables with computed columns (PostgreSQL stored generated columns, Oracle virtual columns) can be captured whole and prepared: the database computes them again. PostgreSQL identity columns `GENERATED ALWAYS` keep their captured keys; on Oracle, and with `--refresh dbunit`, they fail with the database's reason and nothing is applied (define them `GENERATED BY DEFAULT`).
- Errors from DBUnit's `REFRESH` now show the database's reason.
- Data types are verified per engine (PostgreSQL and Oracle) on both apply paths; see README "Captured dataset" for the known divergences (an empty Oracle `BLOB` or `CLOB` is applied as `NULL`).

## 0.5.1 - 2026-11-25

- Update dependencies with published security fixes: jackson-databind and jackson-dataformat-yaml 2.18.12, PostgreSQL JDBC driver used for builds and tests 42.7.12 (drivers are not distributed, so users should update theirs too), AssertJ 3.27.7 (tests only).
- Fix: `idb-prepare` no longer buffers whole tables in memory while reading the dataset; it reads the file in two streaming passes, so memory does not grow with the dataset. A malformed dataset is now rejected before the pre hook runs.
- Fix: a column that is `NULL` in every captured row is no longer silently left unchanged; `idb-capture` declares the columns of each table in an internal DTD of the Flat XML file and `idb-prepare` applies them. Datasets written by earlier versions still load.
- Fix: the distribution archives now include `LICENSE`, `NOTICE`, `THIRD_PARTY_LICENSES.md`, `LICENSE-DUAL.md` and `COMMERCIAL-EDITION-NOTICE.md`.
- Fix: on PostgreSQL, a dataset that omits a NOT NULL column without a default (for example captured with `SELECT col1, col2`) no longer fails on rows that already exist; such tables are applied with DBUnit `REFRESH`.
- Fix: `.github/CODEOWNERS` names the `EtimoChile/maintainers` team.

## 0.5.0 - 2026-11-25

- Adopt the Apache License 2.0 (`LICENSE`, `NOTICE`, `LICENSE-DUAL.md`, `COMMERCIAL-EDITION-NOTICE.md`, `THIRD_PARTY_LICENSES.md`) and the collaboration model of the Etimo projects (`CONTRIBUTING.md`, `DEVELOPMENT.md`, `.github/CODEOWNERS`).
- Add a CI workflow (`spotless:check`, `mvn verify`, PostgreSQL and Oracle container jobs on pull requests) with JaCoCo coverage: unit coverage is combined with each integration job and uploaded as an artifact.
- Add `SECURITY.md`, `CODE_OF_CONDUCT.md`, issue and pull request templates.

## 0.4.0

- A `jdbcUrl` that does not start with `jdbc:` now fails with a clear message instead of a misleading "No JDBC driver found".
- On PostgreSQL, a `schema` that does not exist fails with "Schema ... does not exist" instead of a later "relation does not exist".
- README states that interrupting `idb-prepare` after the pre hook leaves the data half-prepared and that re-running it is the recovery.
- `idb-capture` reports elapsed time per table and per alias.
- **Breaking:** `idb-init` option `--database` is now `--alias`, matching the `alias` of `case.yml`.

## 0.3.0

- Distribution folder is `initiumdb` (no version in its name) inside `initiumdb-<version>-dist.zip`/`.tar.gz`; every command accepts `--version`; the project version is `0.3.0` and a `Release` GitHub workflow publishes the archives and `SHA256SUMS` when a `vX.Y.Z` tag is pushed from `main`.
- Project bootstrap (Java 25, Maven).
- Add `idb-init` and `idb-crypt` commands.
- `idb-capture` and `idb-prepare` encrypt cleartext secrets in place when they find them (previously they failed asking for `idb-crypt`).
- Logs and errors say `Alias GL (dev) 1 of 2` instead of `Step 1 (GL)`.
- `idb-prepare` reports elapsed time per hook, table, dataset and alias, and `--refresh dbunit` forces DBUnit's original `REFRESH` (default `--refresh optimized`).
- On Oracle (`MERGE`) and PostgreSQL (`INSERT ... ON CONFLICT`), `idb-prepare` applies the dataset with batched upserts instead of DBUnit's row-by-row `REFRESH` (a missing attribute is stored as `NULL`).
- Add `idb-capture` and `idb-prepare` commands (DBUnit Flat XML, `REFRESH`, declared table order) with an environment-variable and encrypted-secrets credential provider.
- Use object names (schema, tables) exactly as written, quote the session schema, and let the engine interpret SQL; generate quoted SQL for dataset operations.
- SQL failures now name the table query, hook statement or guard that failed and show its SQL (queries and hooks are trusted project files).
- `idb-prepare` reads the dataset as a stream and reports each hook and each table (with row count) as it goes.
- `idb-capture` streams rows into the dataset instead of loading every result in memory, and prints a row count per table as it goes.
- Make `idb-capture` reject table or column names that are not valid XML names before writing the dataset.
- Add per-engine profiles for Oracle and PostgreSQL.
- Run `idb-prepare` SQL hooks in autocommit and apply the dataset in a single transaction.
- Keep semicolons inside double-quoted identifiers when splitting SQL hooks.
- Package the four commands as a folder distribution (zip, tar.gz) with launcher scripts.
- JDBC drivers are not bundled; users place them in `drivers/`, and a missing driver gives a clear error.
- `idb-init` takes one or more `--database [ENGINE:]NAME` (upper-cased automatically, optional `--engine` default) instead of generating a fixed example; it is cumulative: new databases are added to existing case, environment and secrets files, with their queries template and empty pre/post SQL hook files, existing entries are never modified, and `--overwrite` is removed.
- SQL hooks keep their comments when executed (optimizer hints are no longer dropped); comment-only hooks run nothing.
- Every command accepts `--help`/`-h`; the `idb-init` usage now documents `[ENGINE:]NAME`.
- Aliases and credential names must be upper case (letters, digits, `_`), validated by every command that reads files; `credential` defaults to the alias; `IDB_<ALIAS>_ENGINE`, `_URL` and `_USER` environment variables can define or override a database, so CI needs no environment file.
- `sql` is optional in `<ALIAS>.queries.yml` tables: it defaults to `SELECT * FROM "<name>"`.
- **Breaking:** a case is a directory: `--case` names it and `case.yml` (now only `version` and `databases: [{alias}]`) is looked up inside; `name`, `queries`, `dataset`, `preSql` and `postSql` are gone and the files are found by convention as `<ALIAS>.queries.yml`, `<ALIAS>.dataset.xml`, `<ALIAS>.pre.sql` and `<ALIAS>.post.sql`; absent hooks run nothing.
- Add conditional SQL statements: a `-- idb:run-if <query>` or `-- idb:skip-if <query>` line comment before a statement runs it only when the guard query returns (or does not return) a row; malformed directives fail the run.
- `idb-init` creates the missing support files of databases that are already in the case.
