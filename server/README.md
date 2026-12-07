# server

The app server: Java 25, Javalin, jOOQ, Flyway, SQLite. Serves the JSON API, its OpenAPI description, the WebSocket
used for change notifications and standalone shutdown, and the built web UI.

Built so far (foundation F2): configuration, `GET /api/health`, the OpenAPI description at `/api/openapi.json`,
the shared error body and the web UI file serving, and the book file (F4, below).

## Run

The entry point is `io.github.seud0nym.moneyredux.server.Main`. A single runnable jar comes with the packaging issues
(#41, #42); until then run `Main` from an IDE or tests.

## Configuration

Order: flags (`--key=value`), then `MONEYREDUX_*` environment variables, then `money-redux.properties`, then defaults.

| Setting | Flag | Variable | Property | Default |
|---|---|---|---|---|
| Mode | `--mode` | `MONEYREDUX_MODE` | `mode` | `standalone` (or `server`) |
| Host | `--host` | `MONEYREDUX_HOST` | `host` | `127.0.0.1` standalone (loopback only: `localhost` and `::1` also accepted), `0.0.0.0` server |
| Port | `--port` | `MONEYREDUX_PORT` | `port` | random free port standalone, `8080` server |
| Data folder | `--data-dir` | `MONEYREDUX_DATA_DIR` | `data-dir` | per-user app-data folder (`docs/architecture.md`) |
| Log folder | `--log-dir` | `MONEYREDUX_LOG_DIR` | `log-dir` | `logs` inside the data folder |
| Properties file | `--config` | `MONEYREDUX_CONFIG` | | `money-redux.properties` in the working folder, if present |

A bad setting stops the server with a reason code and the setting's name, never its value.

## API errors

Every error response is `{"code": "NOT_FOUND", "params": {}}`: a code from `ErrorCode` and string parameters, never an
English sentence or exception text. Throw `ApiException` from a handler to return one. An unexpected exception is
logged by class name only and returned as `INTERNAL_ERROR` (500).

## Web UI

Files under `/web` on the classpath are served, and any other non-API path returns `/web/index.html` (the
single-page app's routes). The Maven build runs the `web/` build and copies `web/dist` there (see `web/README.md`; Node is
needed, or use `-Dweb.skip=true`). Without it the server logs `web_ui.missing`
and serves only the API.

## The book file

`Book.create(path, log)` makes a new SQLite file and migrates it; `Book.open(path, log)` opens an existing one and
brings it up to date (it never creates a file, and refuses one that is not a book without touching it);
`close()` ends it. Queries go through `book.dsl()` (jOOQ). Failures are a `BookException` with a reason
(`NOT_FOUND`, `ALREADY_EXISTS`, `NOT_A_BOOK`, `OPEN_FAILED`, `MIGRATION_FAILED`), never a message or a path.

- Every connection, Flyway's too, comes from `ConnectionFactory`, the only class that uses `org.sqlite`: WAL,
  `foreign_keys = ON`, a 5 s busy timeout. File encryption (D12) later changes that class alone.
- Migrations are `src/main/resources/db/migration/V<n>__<name>.sql`, append-only. `V1__core.sql` is the book,
  accounts, payees, categories, classifications, transactions and statements (`docs/schema-design.md` 3.1 to 3.4).
  It replaced the foundation's placeholder V1, so books made before it cannot be opened: make them again.
- jOOQ classes (`...server.db`) are generated at build time into `target/generated-sources/jooq`: the migrations are
  applied to a scratch file in `target/codegen`, which jOOQ reads. Never committed, never edited. Every SQLite
  `INTEGER` is generated as `Long` (cents and epoch milliseconds overflow `Integer`). jOOQ reads each table's SQL to
  find its keys, so `CHECK`s use only what its parser knows: no `GLOB` or `printf`, and `COLLATE` straight after the
  type. Its open-source parser cannot read `CREATE TRIGGER`; the `Cannot parse SQL` lines it logs for triggers at
  INFO are expected.
- New rows get their `uid` from `Uid.next()` (UUIDv7). Ordinary inserts and updates leave `created_at_ms` and
  `updated_at_ms` to the triggers. Sync and restore, which must keep a row's saved times, supply both on insert and
  `updated_at_ms` on update; the triggers then keep them. `deleted_row` is written only by triggers. Never use
  `INSERT OR REPLACE` (or `REPLACE`) on a user-data table: SQLite's implicit delete does not fire the delete trigger,
  so the replaced row would leave no tombstone. Use an upsert (`ON CONFLICT ... DO UPDATE`), which keeps the `uid`.
- `Seed` loads the starter data a new book gets (`docs/schema-design.md` section 7) from `src/main/resources/seed/`:
  `currencies`, `accountGroups(locale)` and `categories(locale)`. Localised files are under `seed/<locale>/`, with
  fallback to the language and then `en`.
- `mvn verify -pl server -am -Psqlite-crypt` builds and tests on `sqlite-jdbc-crypt`. CI runs it as a separate job
  that may fail without blocking (design question 18).
