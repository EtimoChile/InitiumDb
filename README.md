# InitiumDb

**Version-controlled test data for non-production relational databases: capture once, prepare before every test run.**

InitiumDb captures selected records from development or QA databases and prepares those records again before automated test suites. The datasets are stored as version-controlled files alongside the tests, making the initial data setup repeatable without requiring a database clone or proprietary test framework.

InitiumDb is intended **only for development and QA databases, never production**. It does not provision databases, create schemas or control objects, manage grants, or execute application tests.

> **Project status:** early releases (0.x). `idb-init`, `idb-crypt`, `idb-capture` and `idb-prepare` are implemented for Oracle and PostgreSQL and published on [GitHub Releases](https://github.com/EtimoChile/InitiumDb/releases); behavior and configuration may still change between 0.x versions (see [`CHANGELOG.md`](CHANGELOG.md)).

## Overview

- **Capture only what matters.** Developers first establish the desired data manually, using application interfaces or SQL. `idb-capture` then executes configured `SELECT` statements and exports the selected rows.
- **Prepare test data on demand.** `idb-prepare` applies saved datasets to a target development or QA environment before tests.
- **Keep test definitions in Git.** Case definitions, queries, SQL hooks and datasets live in the application's test repository.
- **Separate logical and physical configuration.** A case references logical database aliases; environment configuration maps them to JDBC connections.
- **Keep credentials outside test artifacts.** Secrets are resolved at runtime, for local executions and CI/CD alike.
- **Respect declared order.** Database steps and table rows are processed in the order specified; InitiumDb does not discover or reorder foreign-key dependencies.
- **Stay framework-agnostic.** Playwright is a typical E2E framework to pair it with, but InitiumDb does not depend on it.
- **Fail simply.** On error, report the failure and return exit code `1`. There are no checkpoints or partial-run resumption mechanisms; the operator or pipeline reruns the command from the beginning.

## Workflow

A test data case is built iteratively, in a non-production environment, until the automated test passes twice in a row on data restored by `idb-prepare`:

```mermaid
flowchart LR
    A["Prepare data<br/>manually"] --> B[idb-capture]
    B --> P[idb-prepare]
    P --> C[Run test]
    C --> D{Result}
    D -- Passed --> Q{"Second pass<br/>in a row?"}
    Q -- Yes --> G[Commit]
    Q -- No --> P
    D -- "Test or system<br/>defect" --> E["Fix test<br/>or system"]
    E --> P
    D -- "Data defect" --> H["idb-prepare,<br/>fix data"]
    H --> B
```

1. **Prepare the data manually** with whatever means suit the case: application maintenance screens, SQL, or other systems of the organization. InitiumDb does not build the scenario.
2. **Capture** it with `idb-capture` once the data is ready for the test.
3. **Prepare and run the test.** Run `idb-prepare`, then the automated test. When the test fails, the developer decides the cause:
   - **Test or system defect.** The data was right. Fix the test or the system under test and go back to `idb-prepare`, which restores the captured data the failed run modified. No new capture is needed.
   - **Data defect.** The data was not what the test needs. Run `idb-prepare` to return to the captured state, fix the data manually (or the capture queries or hooks, when the problem lies there), and capture again.
4. **Pass twice in a row.** After a pass, run `idb-prepare` and the test once more. The first pass can still rely on data left in the database rather than in the datasets; the second shows that `idb-prepare` undoes what a test run changed. It cannot show that the capture missed nothing (see [Uncaptured data](#uncaptured-data)). `idb-prepare` deletes a row a run inserted only in a table configured with `delete: true` (see [Capture queries](#capture-queries)); for any other table, cleanup belongs in the hooks.
5. **Commit** the case definition, queries, hooks and datasets together with the test. From then on, CI/CD runs `idb-prepare` before the test; `idb-capture` is not part of CI/CD.

### Uncaptured data

`idb-prepare` restores only what the datasets and hooks contain. If a test needs data the capture missed, and the test itself does not change that data, the test still passes every run in the environment where the case was built: the data is simply there. The omission shows up later, when something outside the case changes or removes that data (another automated test, a manual change, a refresh of the environment) or when the case runs on a different database. In end-to-end tests that cross services of several business domains, the data a test depends on is hard to know in full, so this cannot be ruled out.

**When a published case starts failing, always consider an omission in the capture as a possible cause**, not only a defect in the test or the system. Once found, add the missing data to the capture queries (or the hooks), run `idb-prepare`, make sure the data the capture missed is in the right state in the database, run `idb-capture`, and commit the case with its new dataset, so the same omission does not recur.

Practices that reduce omissions:

- **Determine the required data in depth.** Follow what each step of the test reads across the services involved, not only the records it visibly creates or shows.
- **Use disjoint data in unrelated tests.** Cases that do not share rows (own customers, contracts, codes) cannot break each other; shared rows are the most common source of interference.
- **Enable database or JDBC tracing** while building the case (SQL logs, engine traces, a JDBC proxy) and compare the tables the test reads with the tables captured. Each table read but not captured is either reference data that every environment is expected to hold or an omission.
- **Keep a catalog of data requirements per service**: which data each service operation reads. It grows with every omission found and shortens the analysis of the next case that uses the same services.

## Scope and design principles

1. **Non-production use only.** Intended targets are development and QA databases. Access controls and independently verified connection settings should prevent accidental production access; a YAML environment label alone is not a security boundary.
2. **Four executables only.** `idb-capture` and `idb-prepare` operate on data; `idb-init` and `idb-crypt` set up configuration and local secrets.
3. **Sequential execution.** No parallelism or dependency graph. The author of the case controls the order of database steps, queries and dataset tables.
4. **No database installation.** No InitiumDb tables, locks, users, roles, grants, sequences or other objects are created.
5. **No automatic recovery.** No persisted execution state or resume-from-checkpoint logic.
6. **Database-enforced integrity.** Existing foreign keys and constraints remain authoritative. If an operation violates a constraint, the database reports an error and the command fails.
7. **Minimal privilege.** `idb-capture` requires read access to selected tables; `idb-prepare` requires only the DML privileges needed for the configured data and optional SQL hooks.
8. **No production-data-management guarantees.** InitiumDb is not an ILM, archiving, backup, masking or full database restoration tool.

## Installation

### Download

Releases are published on the project's GitHub page, under **Releases** (`https://github.com/EtimoChile/InitiumDb/releases`). Each release attaches:

- `initiumdb-<version>-dist.zip` and `initiumdb-<version>-dist.tar.gz`: the same distribution in two formats;
- `SHA256SUMS`: checksums of both archives (`sha256sum -c SHA256SUMS`).

CI can fetch a fixed version with `curl -LO https://github.com/EtimoChile/InitiumDb/releases/download/v<version>/initiumdb-<version>-dist.tar.gz`.

### Layout

Every archive unpacks to a folder named `initiumdb`, without the version, so an upgrade never changes the install path (or the `PATH` entry):

```text
initiumdb/
  bin/   idb-capture, idb-prepare, idb-init, idb-crypt   (shell scripts)
         idb-capture.cmd, idb-prepare.cmd, ...           (Windows)
  lib/   initiumdb jar and its runtime jars (no JDBC drivers)
  drivers/  empty; put your JDBC driver jars here
```

Unpack it where you keep tools (for example `/opt/` or `C:\Util\`) and put `initiumdb/bin` on the `PATH`. To upgrade, replace `lib/` and `bin/` with the new ones (keep `drivers/`), or unpack the new version over a fresh folder and copy `drivers/` across. Every command prints the installed version with `--version` (for example `idb-prepare 0.3.0`).

The launchers use `JAVA_HOME` when it is set and otherwise `java` from the `PATH`; Java 25 or later is required. Extra JVM options can be passed in `IDB_JAVA_OPTS`. JDBC drivers are not distributed, so their licenses never constrain the Apache 2.0 distribution: download the driver for your engine (PostgreSQL, Oracle, ...) from its vendor and copy the jar into `drivers/`. Without it, the commands fail with a message pointing to that folder.

### Building from source

`mvn package` builds the same distribution under `target/`. Building, testing and the release procedure are described in [`DEVELOPMENT.md`](DEVELOPMENT.md).

## Commands

```bash
idb-capture --case path/to/testdata/regression --environment dev [--config-dir dir]
idb-prepare --case path/to/testdata/regression --environment qa [--config-dir dir] [--refresh optimized|dbunit]
idb-init --case path/to/testdata/regression --environment dev --alias CRM [--alias postgresql:BILLING ...] [--engine oracle|postgresql] [--config-dir dir]
idb-crypt --environment dev [--case path/to/testdata/regression] [--config-dir dir]
```

`idb-init` and `idb-crypt` are described under [Initialization](#initialization) and [Local secrets](#local-secrets). `idb-capture` and `idb-prepare` may run manually. `idb-capture` is **not** part of CI/CD. `idb-prepare` is normally invoked by CI/CD before tests, but can also be invoked manually.

The `--environment` argument selects `<environment>.yml` in the configuration directory, which is `~/.initiumdb` unless `--config-dir` is given.

Every command accepts `--help` (or `-h`), which prints its usage, and `--version`, which prints the installed version; both write to standard output and exit with code 0 without touching any file.

### `idb-capture`

```bash
idb-capture --case path/to/testdata/regression --environment dev [--config-dir dir]
```

1. Read the case definition and the selected environment configuration.
2. Resolve each logical database alias and its password.
3. Select the rows of every configured table (all its columns, within its `where`, ordered by key) in their declared order.
4. Write the selected records to the dataset files, using DBUnit Flat XML format.
5. Exit successfully only if the capture completes.

`idb-capture` does not construct the test scenario: the developer has already prepared the desired data. Captured datasets must be reviewed before committing them to Git; **InitiumDb does not automatically anonymize or mask data**.

Before any query runs, every configured table is looked up in the database: a table that has **no primary key** and no declared `key`, one that **has a primary key and declares a `key`**, whose `key` names a column it does not have or one of a type that cannot be a key, or leaves out an identity column, or whose name reaches no table (see [Tables of other schemas](#tables-of-other-schemas)), fails the capture with its name. `idb-prepare` matches rows by key and could not apply it (see [`idb-prepare`](#idb-prepare)); the check is repeated there, because the target database may differ.

Rows are streamed from the database straight into a temporary file (`.idb-capture-*.tmp`, next to the dataset) and never held in memory; no extra query is run to count them. Each table is reported with its row count and elapsed time when it finishes (`CUSTOMER: 120 row(s) in 0.42 s`), then the dataset total (`dataset: 480 row(s) in 3.05 s`) and the alias line (`Alias GL (dev) 1 of 2: captured 6 table(s), 480 row(s) into ... in 3.10 s`). The temporary file replaces the dataset only when every table succeeded, so a failed or interrupted capture keeps the previous dataset.

### `idb-prepare`

```bash
idb-prepare --case path/to/testdata/regression --environment qa [--config-dir dir] [--refresh optimized|dbunit]
```

1. Read the case definition and the selected environment configuration.
2. Resolve each logical database alias and its password.
3. Process the configured database steps sequentially.
4. For each alias, run the optional hook `<ALIAS>.pre.sql`, apply the dataset, then run the optional hook `<ALIAS>.post.sql`.
5. Exit successfully only if the whole case completes: every hook and every table, in every alias.

The dataset is read as a stream and never held fully in memory, whatever its size: a first streaming pass reads its structure (and rejects a malformed XML file before the pre hook runs), a second one applies the rows. Progress is printed as it happens: the statements run by each hook (`pre hook: 3 of 4 statement(s) run`, the `-- idb:` directives of [Conditional statements](#conditional-statements) and [Hook variables](#hook-variables) are not counted) and each table with its row count (`CUSTOMER: 120 row(s)`), then the alias line (`Alias GL (dev) 1 of 2: prepared 6 table(s), 480 row(s) from ... in 13.37 s`; the environment name is shown, never the JDBC URL). No query is run to count rows.

By default the dataset operation is an **upsert**: update matching rows and insert missing rows, matched by primary key. An upsert **does not delete unrelated or extra rows**, so `idb-prepare` does not promise to restore an entire database or table to an exact snapshot. A table declared with `key` or `delete` in the queries file is **merged by key** instead (see [Merge by key](#merge-by-key)); with `delete: true`, **`idb-prepare` deletes the rows of its `where` scope that the dataset does not hold**. That is the only way `idb-prepare` deletes data outside the hooks. Anything else beyond applying the dataset is left to the optional SQL hooks, by design: case-specific cleanup, sequence values, triggers and generated identifiers. InitiumDb does not resynchronize sequences, disable triggers or regenerate keys on its own.

`--refresh` selects how the upsert is carried out. The default, `--refresh optimized`, uses the engine's own statement (`MERGE` on Oracle, `INSERT ... ON CONFLICT DO UPDATE` on PostgreSQL); `--refresh dbunit` applies every table with DBUnit's `REFRESH`, which allows comparing both. With either, every table in the dataset needs a primary key, unless it is merged by key, and `idb-prepare` fails on a table without it. With `optimized`, a table still falls back to DBUnit's `REFRESH` when it has LOB or engine-specific column types, and on PostgreSQL also when its dataset omits a NOT NULL column without a default (a dataset written by hand with only some columns), because `INSERT ... ON CONFLICT` checks NOT NULL before it looks for the existing row. Tables merged by key ignore this option.

The optimized apply exists for speed and is implemented for Oracle and PostgreSQL. DBUnit's `REFRESH` sends each row on its own and first checks whether it exists (a `SELECT COUNT(*)`, then an `UPDATE` or `INSERT`), so every row costs two exchanges with the database. The upsert needs no check, and sends rows in groups of 500, one exchange per group. The result is the same for a captured dataset, which declares every column of a table and writes no attribute for a `NULL`: both operations store `NULL` there, in a row that exists and in a new one. They differ only for a dataset written by hand: a column it does not declare is left unchanged, and a `NULL` in a `NOT NULL` column that has a default takes the default in a row `REFRESH` inserts.

The output reports elapsed time per hook, per table, for the whole dataset (with the operation used, and the tables merged by key: `(optimized; merged by key: AUDIT_LOG)`) and per alias; the per-table time includes applying its rows, because the file is read as fast as the database accepts it.

SQL hooks (`<ALIAS>.pre.sql`, `<ALIAS>.post.sql`) run in **autocommit**, exactly as written: each statement is committed as it runs, and a hook that contains its own `COMMIT`, `ROLLBACK` or DDL behaves as the engine defines. The dataset is **committed in batches**: with the optimized apply and the merge by key after each group of 500 statements, and after each table applied with DBUnit's `REFRESH` (which would otherwise commit once per row). No transaction spans the whole dataset, so a large dataset does not hold row locks, Oracle undo or PostgreSQL's vacuum horizon until its end. Constraints declared `DEFERRABLE INITIALLY DEFERRED` are checked at each of these commits: a row may reference a later row of the same batch (or of the same table, with `REFRESH`), not one further on. A failure rolls back only the batch or table in progress. Nothing is rolled back across hooks, batches, tables or steps: a failure stops the run, previously committed changes remain, and there is **no distributed transaction**. Re-running the entire `idb-prepare` command is the recovery strategy, so SQL hooks must be **idempotent**, or guarded so that a repeat does nothing (see [Conditional statements](#conditional-statements)): for example `DELETE` then `INSERT`, `MERGE`, or `TRUNCATE`; avoid relative updates such as `balance = balance + 100` and statements that advance sequences.

**A failed or interrupted run leaves the data inconsistent.** Hooks commit statement by statement and the dataset commits batch by batch, so a run that fails or is stopped (Ctrl+C, a lost connection, a timeout) may leave the case partly prepared. Only a successful run of the whole `idb-prepare` command brings it back to a consistent state.

**SQL hooks are plain SQL, by design.** A hook script is a sequence of SQL statements, each ending in `;`. InitiumDb does not run procedural blocks (PL/SQL, `DO $$ ... $$`): it is not a scripting runtime, and hooks stay declarative and comparable across engines. Repeatability comes from writing idempotent statements, not from procedural logic. Comments (`-- ...`, `/* ... */`, including optimizer hints such as `/*+ ... */`) are sent to the database exactly as written and never split a statement; a script made only of comments is valid and runs nothing. A hook file that is absent or empty runs nothing.

### Conditional statements

A statement that is not idempotent can be made safe to repeat with a guard: a line comment that starts with `idb:`, placed before the statement it controls.

```sql
-- idb:skip-if SELECT 1 FROM app.config WHERE k = 'seeded'
INSERT INTO app.config (k, v) VALUES ('seeded', '1');

-- idb:run-if SELECT 1 FROM app.customer WHERE customer_id = 1001
UPDATE app.customer SET status = 'ACTIVE' WHERE customer_id = 1001;
```

- `-- idb:run-if <query>` runs the next statement only if the query returns at least one row; `-- idb:skip-if <query>` runs it only if the query returns none. The query is the rest of the line (a trailing `;` is optional) and is run in autocommit like any hook statement.
- A directive applies to **one** statement, the next one. There is no nesting, `else` or procedural logic (see above). Statements without a directive always run.
- The directive comment is not sent with the statement it controls, but its query is run against the database, and the result decides whether that statement runs. A directive is not counted among the statements run. Every other comment keeps no special meaning, including block comments, and the file remains valid SQL for other tools, which read the directive as an ordinary comment and run every statement.
- To keep a typo from silently running a statement that was meant to be conditional, a `-- idb:` comment must be a valid directive: an unknown name, a missing query, two directives for one statement, a directive after the statement has begun or a directive with no statement after it fail the run before any hook of that alias runs.

### Hook variables

A hook can read values from the database and use them in later statements, for example to move a sequence past the keys the dataset applied, which Oracle only accepts as a literal:

```sql
-- idb:set SELECT max(customer_id) AS max_id, max(created) AS last_created FROM app.customer
ALTER SEQUENCE app.customer_seq RESTART START WITH ${max_id};
DELETE FROM app.customer_log WHERE created > :last_created;

-- idb:set SELECT sequence_name AS seq FROM user_sequences WHERE sequence_name LIKE 'ORDER%SEQ'
ALTER SEQUENCE $${seq} RESTART START WITH 1000;
```

- `-- idb:set <query>` runs the query (the rest of the line, a trailing `;` is optional) and stores each column of its result as a variable named after the column's label. The query must return **exactly one row**, and every label must be a valid name (letters, digits and `_`, not starting with a digit) used once, so give expressions an alias (`max(id) AS max_id`). `idb:set` stands alone between statements: it is not attached to the next statement and cannot be guarded. Its lines count as neither statements nor guards in the output, which lists the names set (`post hook: set MAX_ID, LAST_CREATED`).
- Names are case-insensitive. A later `idb:set` overwrites a variable of the same name. Variables live for one alias: a variable set in the pre hook can be used in the post hook, and the next alias starts with none.
- A variable is referenced in hook statements, guard queries and `idb:set` queries in three ways:
  - `:name` is a **bind variable**, sent to the database with its type, so it works for any type, including `NULL`. It starts with a `:` that does not follow a letter, digit, `_` or another `:`, so `::` casts and array slices such as `a[lo:hi]` are left alone. A statement with bind variables is sent as a prepared statement; on PostgreSQL, write a `?` operator in such a statement as `??`.
  - `${name}` writes the value as an **SQL literal**, for the places that take no bind variable, such as DDL. The literal is written the same way whatever the locale or session settings, and only for the types below; any other type, or `NULL`, fails the run (use a bind variable, or `coalesce` in the `idb:set` query).
  - `$${name}` writes the value **as is**, for object names. The value must be text that is an identifier (a letter or `_`, then letters, digits, `_`, `$` or `#`), optionally qualified by a schema (`APP.CUSTOMER`); anything else fails the run. `$${` is read before `${`, so `SYS$${X}` is `SYS` followed by `$${X}`.
- Nothing is replaced inside string literals or comments, PostgreSQL's `E'...'`, `$$...$$` and `$tag$...$tag$` strings and nested `/* */` comments and Oracle's `q'[...]'` strings included; `$${` always starts an identifier reference, never a dollar-quoted string. Inside a double-quoted identifier only `$${name}` is, with an unqualified identifier, so a mixed-case name is written `"$${name}"`.
- A reference to a variable that is not set fails the run, naming it. InitiumDb never prints variable values: progress shows only their names, and errors show the statement as written in the hook, also where the database's message quotes the SQL it received. A database message can still quote table data on its own (for example the duplicate key of a constraint violation).
- Moving an Oracle identity or sequence is DDL and needs the privileges the engine requires for it.

| Column type | Oracle | PostgreSQL | `${name}` writes |
|---|---|---|---|
| Exact number | `NUMBER`, `INTEGER`, `FLOAT` | `smallint`, `integer`, `bigint`, `numeric` | plain notation, no exponent: `12345`, `-1234.50` |
| Text | `CHAR`, `VARCHAR2`, `NCHAR`, `NVARCHAR2` | `char`, `varchar`, `text` (and enums) | `'O''Brien'`: single quotes, each `'` doubled, padding kept; on PostgreSQL text holding a backslash is written `E'C:\\tmp'`, each `\` also doubled, so it does not depend on `standard_conforming_strings` |
| Date | `DATE` | `date` | Oracle `TO_DATE('2026-11-27 13:45:00', 'YYYY-MM-DD HH24:MI:SS')`; PostgreSQL `DATE '2026-11-27'` |
| Timestamp | `TIMESTAMP` | `timestamp` | `TIMESTAMP '2026-11-27 13:45:00.123'`, fraction without trailing zeros, none when zero |
| Boolean | — | `boolean` | `TRUE`, `FALSE` |

Floating point (`BINARY_FLOAT`, `BINARY_DOUBLE`, `real`, `double precision`), types with a time zone, LOBs, binary types, intervals, `json`, `uuid`, arrays and Oracle's `BOOLEAN` have no literal: use them as bind variables.


## Example repository layout

```text
repo-app/
  e2e/
    playwright/
      tests/
        regression/
          invoice.spec.ts
          credit-limit.spec.ts
      testdata/
        regression/            # the directory is the case
          case.yml
          CRM.queries.yml
          CRM.dataset.xml
          CRM.pre.sql
          CRM.post.sql
          BILLING.queries.yml
          BILLING.dataset.xml
```

Ready-to-copy examples for Oracle and PostgreSQL live in [`examples/`](examples): each has a `schema.sql` (disposable dev database only), a `config/dev.yml` environment, a `config/secrets.example.json` and a `testdata/regression` case. Copy `secrets.example.json` to `dev.secrets.json`, set the password and run `idb-crypt --environment dev --config-dir examples/<engine>/config`. The opt-in integration tests run both examples end to end as shipped against disposable containers.

The location is illustrative: InitiumDb does not require a particular Playwright or application directory layout. **The directory is the case**: `--case` names it, its name is the case name, and it holds a `case.yml` plus, for each database alias, files with fixed names (below).

## Case configuration

`case.yml` (always this name, inside the case directory) lists **which** databases to process and in what order, not **where** they are hosted or **how** to authenticate. What to capture and prepare is in files whose names are fixed by convention.

```yaml
version: 1
databases:
  - alias: CRM
  - alias: BILLING
```

- `version`: configuration format version.
- `databases`: **ordered** list of steps, each with the logical database `alias`, resolved by the environment configuration.

For each alias the case directory holds:

| File | Used by | Purpose |
| --- | --- | --- |
| `<ALIAS>.queries.yml` | `idb-capture` (and `idb-prepare` for the schema and the tables merged by key, when present) | ordered tables to capture, with their scope and key |
| `<ALIAS>.dataset.xml` | both | Flat XML dataset written by `idb-capture` and applied by `idb-prepare` |
| `<ALIAS>.pre.sql` | `idb-prepare` | optional hook run before the dataset; absent or empty runs nothing |
| `<ALIAS>.post.sql` | `idb-prepare` | optional hook run after the dataset; absent or empty runs nothing |

A missing queries file fails `idb-capture`; a missing dataset file fails `idb-prepare`. Two cases never share files: each lives in its own directory.

### Capture queries

Example `CRM.queries.yml`:

```yaml
schema: CRM_OWNER
tables:
  - name: CUSTOMER
    where: CUSTOMER_ID IN (1001, 1002)
  - name: ACCOUNT
    where: CUSTOMER_ID IN (1001, 1002)
    delete: true
  - name: AUDIT_LOG
    where: CUSTOMER_ID IN (1001, 1002)
    key: [CUSTOMER_ID, LOGGED_AT]
  - name: PRODUCT
```

Each entry names a table and, optionally:

- **`where`**: the condition that selects its rows (the scope), written as SQL without the `WHERE` keyword; it may span several lines and end with a comment. Without it the whole table is the scope. InitiumDb builds the query itself: `SELECT * FROM "<name>" WHERE (<where>) ORDER BY <key>`. Every column is captured, and rows are ordered by key, so the dataset file is deterministic. `idb-prepare` uses the same scope for a table merged by key.
- **`key`**: the column, or list of columns, that identifies the rows of the table. It is **only for a table without a primary key**, where it is required; a table with one is identified by it, and a `key` declared on such a table fails the capture and `idb-prepare` naming the table. The `key` must include every column the database assigns itself (identity columns): the merge never compares or updates them, so a key without one would report rows as equal that differ in it, and the table is rejected naming the column. It need not be unique: rows that share a key are matched among themselves.
- **`delete`**: `true` deletes the rows of the scope that the dataset does not hold when the dataset is applied. The default is `false`.
- **`hint`**: an optimizer hint for the queries that read the scope, written as the text inside the hint comment, without `/*+` and `*/` (for example `hint: INDEX(AUDIT_LOG AUDIT_LOG_CUSTOMER_IX)`). InitiumDb places it right after `SELECT`, the only place a hint is read: `SELECT /*+ <hint> */ * FROM ...` when capturing, and in the read of the target when `idb-prepare` merges the table by key. Oracle reads it natively; PostgreSQL reads it only with the `pg_hint_plan` extension, and otherwise ignores it as a comment. A hint never changes which rows are read or their order. A hint that holds `/*` or `*/` is rejected naming the table.

A table with `key` or `delete` is merged by key by `idb-prepare` (see [Merge by key](#merge-by-key)) and must appear only once in the file. The databases sort the rows, not InitiumDb: the source database when the dataset is captured, the target database when it is applied, and `idb-prepare` only compares the two streams to merge them. A key column must therefore have a type that sorts the same way on both databases and in that comparison: numbers, text (`CHAR`, `VARCHAR`, `NVARCHAR` and their variants, ordered by Unicode code point; see [Merge by key](#merge-by-key) for when an index on the key can serve that order), dates and timestamps without a time zone, binary values, booleans and, on PostgreSQL, `uuid`. Floating-point numbers (`BINARY_DOUBLE`, `double precision`), LOBs, intervals, types with a time zone and object types cannot be a key, nor can a computed column (it is never written), and the table is rejected naming the column.

**`sql` was removed** (DEC-027). A file that still has it fails naming the table: keep only its condition as `where` (`sql: SELECT * FROM CUSTOMER WHERE CUSTOMER_ID IN (1001, 1002)` becomes `where: CUSTOMER_ID IN (1001, 1002)`). A column list, a join or an `ORDER BY` has no replacement: every column is captured, and rows are ordered by key. An optimizer hint (`SELECT /*+ ... */`) could not be kept until `hint` was added (DEC-028): it goes after `SELECT`, which InitiumDb writes, so it never fits in `where`; move its text to `hint`. A condition on another table is written as a subquery (`where: CUSTOMER_ID IN (SELECT CUSTOMER_ID FROM CUSTOMER WHERE STATUS = 'ACTIVE')`).

The order of `tables` is significant: the dataset keeps it and `idb-prepare` applies the tables in that order. Conditions are supplied by trusted project maintainers; they are not a general-purpose untrusted SQL input interface.

#### Merge by key

`idb-prepare` applies a table with `key` or `delete` in Java, without DBUnit's `REFRESH`, whatever `--refresh` says. It reads the scope of the table from the target (the `where` above, ordered by key, with the `hint` if any) together with each row's locator (`ROWID` on Oracle; on PostgreSQL `ctid` and the table that holds the row, since a table is read with those that inherit from it), and matches it with the dataset rows, which come in the same order:

- a target row identical to a dataset row of the same key, in every column except LOBs, is left untouched; its LOBs are rewritten only when they differ;
- the remaining rows of a key are paired, and each target row is updated by its locator;
- dataset rows left over are inserted;
- target rows left over are deleted by locator when `delete` is `true`, and kept otherwise.

The output reports, per table, how many rows were unchanged, updated, inserted and deleted (`AUDIT_LOG: merged by key CUSTOMER_ID, LOGGED_AT: 120 unchanged, 2 updated, 1 inserted, 3 deleted`), or kept without `delete` (`3 not in the dataset, kept`). Running the same dataset again writes nothing. Statements are sent and committed in groups of 500. Only foreign keys the database enforces at that point count, read on the connection that writes after the pre hook has run: an Oracle constraint that is `ENABLED`, or a PostgreSQL foreign key whose delete trigger fires in the session (not disabled by `ALTER TABLE ... DISABLE TRIGGER`, nor skipped by `session_replication_role = replica`), whatever schema the referencing table is in (see [Tables of other schemas](#tables-of-other-schemas)). Extra rows are deleted in the same pass when no other table of the case references the table, or every such reference is `ON DELETE CASCADE` (a child row the cascade removes and the dataset still holds is inserted again when its table is merged). When a table of the case references it without cascade (`SET NULL` included), or it references itself, the extra rows are reported as `3 to delete` and deleted once every table has been applied, in reverse order of the `tables` list (also for a table absent from the dataset), so the rows of a child table go before those of its parent (`PARENT: 3 deleted`, or `2 of 3 deleted` when a row was already gone). In a table that references itself, a row is deleted only once no other row references it, so a child row goes before its parent whatever their keys; a row still referenced by a row the dataset keeps fails on the foreign key, as the database defines. A table with `delete` that has no rows in the dataset (a capture writes no element for an empty table) has its whole scope deleted.

Neither side is held in memory: the dataset rows are read as a stream and the target scope is read on a second connection while the first one writes and commits, so a table holds in memory only one group of rows with the same key, plus the locators of the rows whose delete waits for the other tables. The dataset rows of the table must therefore be in key order, as `idb-capture` writes them; a row out of order (for example after a hand edit) fails the table naming the row, so capture it again or move the row. The database orders the key as stored where that is already the order InitiumDb compares (text by Unicode code point, `NULL` last), so an index on the key can serve it: on Oracle, `CHAR` and `VARCHAR2` in an AL32UTF8 database, unless the column declares a collation of its own such as `BINARY_CI` (the session uses `NLS_SORT = BINARY`); on PostgreSQL, columns whose collation is `C`, `POSIX` or of the `builtin` provider. Other text columns are ordered by an expression (`COLLATE "C"`, or a conversion to UTF-8), which the database sorts without the index. If the database returns a row out of order, the table fails naming it.

#### Tables of other schemas

A case names its tables without a schema, and each one is the table that unqualified SQL reaches in the session: first a table of the session's schema (`schema`, or the user's default), then, on Oracle, the table a synonym points to, and on PostgreSQL a table of a later schema of the `search_path`. That is how a table of another schema of the same database joins a case, for example a child table whose foreign key must hold back the deletes of its parent (see [Merge by key](#merge-by-key)). The dataset keeps the unqualified name, so the source and the target may keep the table in schemas of different names, as long as each environment reaches it under the same name. Neither the dataset nor `queries.yml` holds a schema per table.

- **Oracle**: create a private synonym in the session's schema (`CREATE SYNONYM APP.AUDIT_LOG FOR AUD.AUDIT_LOG`) or a public one; a private synonym, or any object of the schema with that name, comes before a public synonym, chains of synonyms are followed, and a synonym through a database link reaches no table. The synonym may have another name than the table; the case uses the synonym's name.
- **PostgreSQL**: list the schemas in the `search_path`, in the JDBC URL of each environment (`jdbc:postgresql://host/db?currentSchema=app,audit`) or for the role (`ALTER ROLE crm SET search_path = app, audit`), and leave `schema` out of `queries.yml`, since it would replace the path with one schema. When two schemas of the path hold a table of the same name, the first one wins, as it does for any unqualified SQL.

The connecting user needs the same privileges on those tables as on its own (see [Captured dataset](#captured-dataset)): on Oracle grants on the target table, on PostgreSQL also `USAGE` on its schema. A name that reaches no table fails `idb-capture` and `idb-prepare` naming it.

### SQL identifiers and quoting

Two kinds of values follow two different rules:

- **Fields that name database objects** (`schema`, `tables[].name`, `tables[].key`) are written **exactly as in the data dictionary**, with the same case. InitiumDb never folds their case. When it must put one into a statement of its own (such as the session schema), it double-quotes it so the engine takes it literally. For example, `schema: CRM_OWNER` is right for an Oracle schema created unquoted, and `schema: crm_owner` for a PostgreSQL one. Table names may have mixed case (`Customer`) and are matched exactly.
- **SQL and SQL fragments** (`where` in `queries.yml`, hook `.sql` scripts) are sent to the engine unchanged, so the engine's own rules for case and quoting apply: unquoted identifiers fold (upper case in Oracle, lower case in PostgreSQL) and names with mixed case or special characters need double quotes.

When applying a dataset, DBUnit resolves table and column names against the database metadata and generates quoted SQL, so names with mixed case or special characters are handled. Table and column names become element and attribute names in the Flat XML dataset. A name that is a valid XML name (letters, including accented ones, digits, `_`, `-`, `.`, not starting with a digit, `-` or `.`) is stored as written. Any other name (a space, a symbol, a leading digit, `:`) is stored encoded, following the ISO 9075 SQL/XML convention: each such character is written as `_xHHHH_`, its code point in upper-case hexadecimal (`_xHHHHHHHH_` outside the Basic Multilingual Plane), and a literal `_x` inside an encoded name is written `_x005F_x`. For example, a column `"Full Name"` is stored as `Full_x0020_Name` and `"1st"` as `_x0031_st`, while `pos_x` stays `pos_x`. A valid name that already contains an escape (such as `a_x0020_b`) is encoded too (`a_x005F_x0020_b`).

The root element lists the encoded names in its `idb-encoded` attribute, separated by spaces, in their stored form: `table` for a table and `table/column` for a column, for example `<dataset idb-encoded="Order_x0020_Line Order_x0020_Line/Full_x0020_Name">`. `idb-prepare` decodes only the listed names, so the database always sees the real names and a dataset without the attribute (written by hand, or before encoding existed) is read exactly as written. When adding such a name to a dataset by hand, write it encoded and add it to the list.

InitiumDb sets the session's schema itself, quoted, and looks tables up in the schema the database resolves, so schemas created with quoted mixed-case names (for example `"CrmOwner"`) work too; DBUnit, which would fold a schema name to the engine's case, is given none.

### Captured dataset

Example `CRM.dataset.xml`:

```xml
<dataset>
  <CUSTOMER CUSTOMER_ID="1001" NAME="Demo Customer" STATUS="ACTIVE"/>
  <ACCOUNT ACCOUNT_ID="2001" CUSTOMER_ID="1001" BALANCE="50000"/>
</dataset>
```

Flat XML does not write `NULL` values, so a column that is `NULL` in every captured row would not appear at all. `idb-capture` therefore also declares the columns of each table in an internal DTD (`<!DOCTYPE dataset [<!ATTLIST CUSTOMER CUSTOMER_ID CDATA #IMPLIED ...>]>`) right after the XML declaration, and `idb-prepare` treats every declared column as part of the table: it is applied (as `NULL`) instead of being left unchanged. Datasets without the declaration (written by earlier versions or by hand) still load; their columns are the attributes found in the rows. A dataset may not declare entities (`<!ENTITY ...>`): `idb-prepare` rejects it before the pre hook runs. Values have no size limit of their own, however many characters must be escaped in them (`&amp;`, `&lt;`, `&quot;`, ...).

Dates and times without a time zone (PostgreSQL `timestamp`, Oracle `DATE` and `TIMESTAMP`) are written and applied exactly as stored, whatever the time zone of the machine that runs InitiumDb, including wall-clock times that do not exist there because of a daylight-saving change. They are written as `yyyy-MM-dd HH:mm:ss.f` (`2024-09-08 00:30:00.0`, fraction without trailing zeros); a hand-written value may also omit the seconds or the fraction, or use an ISO `T`. Types with a time zone (`timestamptz`, `TIMESTAMP WITH TIME ZONE`) keep their instant.

Text may hold any character, including emoji and other characters outside the Basic Multilingual Plane. XML 1.0 cannot hold some characters, not even as character references: everything below U+0020 other than tab, line feed and carriage return (for example `CHR(1)` or `ESC`), U+FFFE, U+FFFF and unpaired surrogates. `idb-capture` stores a value holding one of them escaped, with the same convention as names: each such character as `_xHHHH_` (its code point in upper-case hex) and a literal `_x` as `_x005F_x`, so `'a' || CHR(1) || 'b'` is stored as `a_x0001_b`. A value that already holds the text of an escape (`_x0041_`) is stored escaped too (`_x005F_x0041_`), so it reads back as written; every other value is stored as is. The root element lists the columns holding escaped values in its `idb-encoded-values` attribute, as `table/column` with the stored names, for example `<dataset idb-encoded-values="CUSTOMER/NAME">`. `idb-prepare` unescapes the values of the listed columns only, so a dataset without the attribute (written by hand, or before escaping existed) is read exactly as written. When adding such a value to a dataset by hand, write it escaped and add its column to the list; a listed column may also hold values written as is, as long as they hold no escape.

Binary values (PostgreSQL `bytea`, Oracle `RAW` and `BLOB`) are written in Base64 and come back byte for byte; large values (`text`, `bytea`, `CLOB`, `NCLOB`, `BLOB` of several megabytes) are written and applied whole. On Oracle an empty `BLOB` or `CLOB` is applied as `NULL`: the dataset keeps it as an empty attribute (`V=""`), but Oracle stores a zero-length value as `NULL`, as it does with `''`.

Numbers keep every digit: PostgreSQL `numeric` and Oracle `NUMBER` (with or without precision, up to 38 digits, from 1E-130 to below 1E126) and Oracle `FLOAT` as exact decimals; binary floating point (PostgreSQL `double precision` and `real`, Oracle `BINARY_DOUBLE` and `BINARY_FLOAT`) bit for bit, written as the shortest decimal that reads back to the same value (`0.1`, `4.9E-324`, `-0.0`), plus `NaN`, `Infinity` and `-Infinity` (also accepted in PostgreSQL `numeric`).

PostgreSQL types that have no JDBC equivalent (`json`, `jsonb`, arrays, enum types, `interval`, `inet`, `cidr`, ...) are written in PostgreSQL's own text form (`{1,NULL,-3}`, `1 year 2 mons`) and applied by letting PostgreSQL convert that text, as it would a literal; `json` keeps its spacing and key order. `boolean` and `uuid` round-trip too.

Columns the database computes (PostgreSQL `GENERATED ALWAYS AS (...) STORED`, Oracle virtual columns) are captured with the rest of the table but never written: `idb-prepare` leaves them out and the database computes them again. Identity columns keep the captured values: `GENERATED BY DEFAULT` on both engines, and on PostgreSQL also `GENERATED ALWAYS`, which the optimized apply writes with `OVERRIDING SYSTEM VALUE`. A `GENERATED ALWAYS` identity cannot be written on Oracle, nor on PostgreSQL with `--refresh dbunit` or for a table that falls back to DBUnit's `REFRESH`: `idb-prepare` fails with the database's reason (`ORA-32795`, `identity column defined as GENERATED ALWAYS`) and applies nothing of that table (tables before it stay committed). Define such columns `GENERATED BY DEFAULT` in development and QA databases. Applying captured keys does not advance the identity's sequence; when later inserts rely on it, resynchronize it in the alias's post hook (on PostgreSQL, `SELECT setval(pg_get_serial_sequence('customer', 'customer_id'), (SELECT max(customer_id) FROM customer));`).

`idb-prepare` applies the tables exactly in the order of the dataset, so a table that references another must come after it: a foreign key violation fails the run and keeps what was committed before it, and running a corrected dataset again completes the case. A reference cycle is loaded by declaring a table twice, first without the reference and then with it. The connecting user does not need to own the schema: `SELECT`, `INSERT` and `UPDATE` on the tables (on PostgreSQL also `USAGE` on the schema) are enough to capture and prepare, and `delete: true` also needs `DELETE`.

## Environment configuration

Environment configuration maps case-level aliases to physical databases. It is kept **separate from case definitions** so the same case can target development or QA without editing its datasets.

Illustrative `dev.yml`:

```yaml
version: 1
environment: dev

databases:
  CRM:
    engine: oracle
    jdbcUrl: "jdbc:oracle:thin:@//dev-crm:1521/CRMDEV"
    username: "TDM_USER"

  BILLING:
    engine: postgresql
    jdbcUrl: "jdbc:postgresql://dev-billing:5432/billing"
    username: "tdm_user"
```

A corresponding `qa.yml` would define the same logical aliases with QA endpoints and users. Environment files may be managed centrally or supplied locally; they need not be committed to each application repository.

**Names.** Database aliases (in `case.yml`, the environment file and the secrets file) must be written in upper case: letters `A-Z`, digits and `_`, starting with a letter. Every command that reads those files rejects other names, and lookups are exact. Environment names are lower-case letters and digits, starting with a letter. Database object names (schema, tables, columns) are a different matter and stay exact (see [SQL identifiers and quoting](#sql-identifiers-and-quoting)).

**Passwords.** The environment file holds none. A password belongs to an alias of an environment, like its URL and user: it comes from a variable (below) or from `<environment>.secrets.json`, under the alias. Aliases that use the same account each have their own entry.

**Environment variables.** Each setting of a database can be given by `IDB_<ENV>_<ALIAS>_ENGINE`, `IDB_<ENV>_<ALIAS>_URL`, `IDB_<ENV>_<ALIAS>_USER` and `IDB_<ENV>_<ALIAS>_PASSWORD`, where `<ENV>` is the environment name in upper case. The variables of several environments can be set side by side, and a command reads only those of its `--environment`. A variable wins over the file, and the environment file may be absent when every database of the case is fully defined by variables, which is the intended setup for CI/CD:

```bash
IDB_DEV_CRM_ENGINE=postgresql IDB_DEV_CRM_URL=jdbc:postgresql://dev-crm:5432/crm \
IDB_DEV_CRM_USER=tdm_user IDB_DEV_CRM_PASSWORD=... \
idb-prepare --case testdata/regression --environment dev
```

Earlier versions used names without the environment (`IDB_<ALIAS>_URL`, `IDB_CREDENTIAL_<NAME>`) and a database could name its secret in a `credential` field. A command fails, naming the replacement, when one of those variables is set for an alias it uses, and also when the environment file still has `credential`. One case is ambiguous: with an alias `QA_CRM` in `dev`, `IDB_QA_CRM_URL` is also the URL of alias `CRM` in `qa`. It is then ignored if `IDB_DEV_QA_CRM_URL` is set or there is a `qa.yml` in the configuration directory.


**Environment portability.** A case captured in one environment (DEV) is applied to others (QA, CI) by these rules:

- **The case carries all the data it needs.** Every record the test reads, including the records the captured rows reference, must be in the case's datasets; nothing is assumed to exist already in the target environment.
- **Identifiers are those of the source environment.** Rows are applied with the keys they had when captured; InitiumDb never remaps or regenerates them.
- **The dataset wins.** A row whose primary key already exists in the target is overwritten with the dataset's values; a row that does not exist is inserted. A table merged by key is matched by its key (its primary key, or the `key` declared for a table without one) instead and, with `delete`, also loses the rows of its scope that the dataset does not hold. A row of the target that holds the same value of another unique key under a different primary key is not matched: the database rejects the row and the run fails, so such conflicts are resolved in the pre hook.
- **Everything else is adapted in the SQL hooks:** environment-specific values, conflicting rows, sequences and any other alignment the target needs. InitiumDb has no per-environment datasets and no value substitution or transformation.

## Connections and secrets

Secrets are never stored in `case.yml` or `dataset.xml`, and never appear in logs.

The built-in password provider reads each password from the `IDB_<ENV>_<ALIAS>_PASSWORD` environment variable, falling back to the encrypted local secrets file (see [Local secrets](#local-secrets)). Other sources, such as a corporate vault or the secret store of a CI/CD platform, can be supported by developing a password provider; see [Password providers](DEVELOPMENT.md#password-providers) in `DEVELOPMENT.md`.

### Initialization

```bash
idb-init --case path/to/testdata/regression --environment dev --alias CRM [--alias postgresql:BILLING ...] [--engine oracle|postgresql] [--config-dir dir]
```

Initialization is **cumulative and never overwrites**. `--alias [ENGINE:]NAME` is repeatable (at least one). `NAME` is converted to upper case and may use letters, digits and `_`; `ENGINE` is `oracle` or `postgresql` (case-insensitive) and defaults to `--engine` (default `oracle`). `--case` is the case directory. For each database it ensures an entry `- alias: NAME` in `case.yml`, and, in the case directory, a `<NAME>.queries.yml` template and empty `<NAME>.pre.sql` and `<NAME>.post.sql` hook files (`idb-prepare` accepts empty hooks; the files are created when missing even if the database was already in the case), and in the configuration directory an entry in `<environment>.yml` (engine and a JDBC URL placeholder for that engine) and an empty entry in `<environment>.secrets.json` (for example `{"CRM": ""}`). Files that do not exist are created; files that exist only receive the databases they do not contain yet; an existing database entry, query file or secret is never modified. Case, environment and queries files are read and written with a YAML library and the secrets file with a JSON library, never as text: a rewritten YAML file keeps its content and key order but **not its comments or layout**. If an existing file cannot be read or extended (for example the environment file declares another environment, or `databases` in the case is not a list) nothing is written. The command reports each file as Created, Updated or Unchanged. It also creates the master key if it does not exist (see below). Templates contain no passwords.

The configuration directory defaults to `~/.initiumdb`. The environment name is made of lower-case letters and digits, starting with a letter.

### Local secrets

```bash
idb-crypt --environment dev [--case path/to/testdata/regression] [--config-dir dir]
```

`<config-dir>/<environment>.secrets.json` maps each database alias to its password. `idb-crypt` encrypts every non-empty cleartext value in place with AES-256-GCM (`enc:v1:aes256gcm:<nonce>:<ciphertext>`); already encrypted and empty values are left untouched, so it is idempotent. `idb-capture` and `idb-prepare` do the same on the fly: when the secrets file is the source of a password and holds cleartext values, they encrypt the whole file in place (creating the master key if none exists), report it on stderr without printing any secret, and carry on with the password; a password given by `IDB_<ENV>_<ALIAS>_PASSWORD` never touches the file. A missing, malformed or non-string-valued secrets file fails with exit code `1`. `--case` is accepted so an `idb-prepare` command line can be reused, but it is not read.

Master key: the `IDB_MASTER_KEY` environment variable (hex of 64 chars, base64 of 32 bytes, or a raw 32-byte value); otherwise `~/.initiumdb/idb.key`, created with owner-only permissions where the file system supports POSIX permissions. This is protection of secrets at rest on one machine, not a vault: anyone holding the key can decrypt. Neither command prints decrypted secrets, and error messages never echo secrets or key material. CI/CD does not need the key or the secrets file: its secret store supplies each password as `IDB_<ENV>_<ALIAS>_PASSWORD`, and other sources can be added with a [password provider](DEVELOPMENT.md#password-providers).

A plain environment label such as `environment: qa` cannot establish that the JDBC endpoint is truly non-production. Deployments should use restricted database accounts and enforce environment boundaries outside InitiumDb as well.

## Integration with CI/CD and E2E test tools

The intended sequence is:

```text
Application deployment (CD)
          |
          v
idb-prepare (CI server)
          |
          v
E2E tests
          |
          v
Test results
```

The CI server invokes InitiumDb as a separate command. The E2E test tool does not need to import InitiumDb or call its API, whichever tool it is. `idb-prepare` is executed **once before the configured suite**, rather than between individual tests.

If `idb-prepare` exits with a nonzero status, the pipeline should fail that stage and not proceed to E2E tests.

## Runtime and database support

- **Implementation language:** Java.
- **Database access:** JDBC.
- **Dataset engine:** DBUnit.
- **Dataset format:** DBUnit Flat XML.
- **Configuration format:** YAML.
- **Initial target engines:** Oracle and PostgreSQL.
- **Distribution:** four Java CLI executables (`idb-capture`, `idb-prepare`, `idb-init`, `idb-crypt`); minimum Java version is 25 (LTS); distributed as a folder with launcher scripts (see [Installation](#installation)).

Engine-specific behavior is isolated in a thin per-engine profile (DBUnit data type factory and properties, session schema). There is no requirement for database-resident InitiumDb code or objects.

## Errors, repeatability and observability

- Commands execute sequentially and stop on failure.
- Successful execution returns exit code `0`; any failure returns `1`.
- Logs identify the case, environment, database alias, current alias (with its position) and error cause without revealing credentials.
- Input validation occurs naturally when commands read configuration and files; invalid input fails the command.
- Re-running `idb-prepare` starts from the first configured alias, even if a prior run partially completed.
- Repeatability depends on the configured dataset and SQL hooks. SQL hooks that are not idempotent can prevent safe reruns; a statement that must not run twice can be guarded with `-- idb:run-if` or `-- idb:skip-if` (see [Conditional statements](#conditional-statements)).

## What InitiumDb does not do

- **Not for production databases.**
- **Not a full rollback or snapshot restore.** Rows outside the dataset are removed only from tables with `delete: true`, within their `where` scope; other changes left by previous tests remain unless the hooks undo them.
- **No automatic referential dependency discovery.** The case author supplies the correct order; database constraints enforce integrity.
- **No parallelism or resume support.**
- **No distributed transactions.** Changes across databases may be partially committed on failure.
- **No automatic masking, synthetic data generation or data transformation.**
- **No creation or management of schemas, permissions or control tables.**

## Security

InitiumDb handles database credentials and real data. Report vulnerabilities privately as described in [`SECURITY.md`](SECURITY.md), not in public issues. Never publish datasets, secrets files or JDBC URLs with credentials.

## Contributing

Bug reports, fixes, tests and documentation are welcome; see [`CONTRIBUTING.md`](CONTRIBUTING.md) and [`DEVELOPMENT.md`](DEVELOPMENT.md). Questions and ideas go to GitHub Discussions.

## License and governance

InitiumDb is licensed under the [Apache License 2.0](LICENSE). See [`NOTICE`](NOTICE), [`LICENSE-DUAL.md`](LICENSE-DUAL.md) (open-source and optional commercial licensing), [`COMMERCIAL-EDITION-NOTICE.md`](COMMERCIAL-EDITION-NOTICE.md) and [`THIRD_PARTY_LICENSES.md`](THIRD_PARTY_LICENSES.md). JDBC drivers are not redistributed; you supply them and their licenses apply.

### Governance and Ownership

- **Maintainer:** Inversiones Etimo SpA — contacto@etimo.cl — https://www.etimo.cl
- **Contributions:** see [`CONTRIBUTING.md`](CONTRIBUTING.md) and [`DEVELOPMENT.md`](DEVELOPMENT.md). Issues and discussions are public; pull requests target `development`.
- **Release model:**
  - `development` is the integration branch for new work.
  - `main` holds stable releases only.
  - Tags (`vX.Y.Z`) and the changelog define official versions.

### Ownership

All intellectual property and trademarks for InitiumDb are owned by **Inversiones Etimo SpA**. Open-source distribution under the Apache 2.0 license does **not** transfer ownership of the software or brand. Any proprietary extensions, hosted services, or commercial editions may be offered solely by Inversiones Etimo SpA.

## Project intent

InitiumDb aims to make **initial test data a reproducible, versioned part of automated testing**, without turning development and QA database preparation into a database administration platform.
