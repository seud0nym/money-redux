# Architecture and decisions

One Java application and one web UI run in two modes, with the same code, UI and database engine in both.

| Mode | Runs on | Binds | Data |
|---|---|---|---|
| Standalone | One PC (Windows, Linux or macOS) | `127.0.0.1` only | SQLite file in the user's folder |
| Server | Container or LXC on a home server | The LAN, with login (local accounts or OIDC) | SQLite file on the server's local disk |

Moving from standalone to server is a copy of the data file.

## Decisions

| Topic | Decision | Why |
|---|---|---|
| Backend | Java 25 LTS, Javalin, JSON API | Compile-time checking; the Money importer is already Java |
| API contract | OpenAPI description published by the server; the web build generates TypeScript types from it | A breaking API change fails to compile instead of failing at runtime |
| Frontend | React + TypeScript + Vite single-page app, installable as a PWA | Largest ecosystem and data-grid libraries; widely known by contributors |
| UI libraries | Mantine (components), TanStack Table and Virtual (register), TanStack Query (API data), Apache ECharts (charts) | Polished defaults and responsive layout; a virtualised register for tens of thousands of rows |
| Database | SQLite in both modes, `STRICT` tables, WAL mode | One file to back up and move; one engine to test |
| Data access | jOOQ with code generated from the Flyway migrations, behind a data-access layer | Queries checked at compile time; a later Postgres option stays contained |
| Portability | Versioned export/import format (zip of JSON) | Backup, no lock-in, the path to any future database |
| Amounts | Integer cents; quantities and prices as scaled integers | No floating-point money |
| Money import | `importer/mny`: copy, open read-only, raw archive of every table, target-neutral staging database | Nothing is lost; the staging model is documented and verified |
| Standalone window | Opening the app starts the local server and opens Edge in app mode (`msedge --app=...`); Chrome or Chromium in app mode on Linux and macOS, else the default browser. No tray icon | Looks like a desktop app, ships nothing extra |
| Standalone lifetime | Each window holds a WebSocket to the server (also used to push changes in server mode). When the last one closes and none reconnects within a 10–30 second grace period, the server shuts down cleanly. A second launch finds the running instance through a lock file and opens another window | Works with any browser; handles reloads, several windows and sleep |
| Distribution, in order | 1. Container image, used from a browser or PWA. 2. The jar, on any OS with Java 25. 3. Windows installer (`jpackage`), unsigned at first | Covers every OS with no signing cost; Windows signing through SignPath Foundation, and macOS packages, when there is demand |
| Internationalisation | Foundations in v1, English only: react-i18next with a lint rule against hard-coded text; `Intl` formatting by locale and currency; locale-aware amount entry; error codes from the server; financial-year start and first day of week as settings; per-locale starter categories; a pseudo-locale for development | Cheap from the first component, costly to retrofit |
| Licence | MIT | Simple for users and contributors |

## v1 scope

Import from Money (all history); accounts, transactions, splits, transfers, payees, three-level categories,
classifications; reconciliation; scheduled bills and a cash-flow forecast; investments (holdings, gains, market
value, manual prices, value-only accounts); loans (rate, term, principal and interest split); multiple currencies
with a base currency; a simple monthly budget; adjustable reports including an annual tax report; backup and
export.

After v1: downloaded transactions from financial institutions, automatic price and exchange-rate updates, receipt
capture on the phone, other importers (QIF, OFX, other apps).
