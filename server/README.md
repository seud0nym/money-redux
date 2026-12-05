# server

The app server: Java 25, Javalin, jOOQ, Flyway, SQLite. Serves the JSON API, its OpenAPI description, the WebSocket
used for change notifications and standalone shutdown, and the built web UI.

Built so far (foundation F2): configuration, `GET /api/health`, the OpenAPI description at `/api/openapi.json`,
the shared error body and the web UI file serving. No database yet (F4).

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
single-page app's routes). The web build (F5) puts `web/dist` there. Without it the server logs `web_ui.missing`
and serves only the API.
