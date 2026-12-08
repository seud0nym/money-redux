# money-redux

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/brand/logo-dark.svg">
    <img src="docs/brand/logo-light.svg" alt="money-redux" width="360">
  </picture>
</p>

An open-source personal finance app for people who outgrew, or lost, Microsoft Money.

Money was discontinued years ago, but plenty of people still keep their books in it. money-redux aims to replace it
without losing any history: import your `.mny` file, then carry on recording, reconciling and forecasting, on your
PC or from your phone.

**Status: early development.** Nothing here is ready for everyday use yet.

## What it will do (v1)

- Import everything from a Microsoft Money file: accounts, transactions, splits, transfers, categories, payees,
  investments, loans, scheduled bills and budgets.
- Fast keyboard-driven transaction entry, and reconciliation against statements.
- Scheduled bills and a cash-flow forecast.
- A proper investments page: holdings, gains and market value.
- A simple monthly budget, adjustable reports, multiple currencies.
- Run it on one PC, or on a home server and use it from any device in a browser.

## How it is built

Java 25 (Javalin, jOOQ, Flyway) with SQLite, and a React + TypeScript web UI. The Money importer reads `.mny` files
with [Jackcess](https://jackcess.sourceforge.io/). See [`docs/architecture.md`](docs/architecture.md).

**Privacy by design:** logs and errors never contain payees, memos, amounts or file names, so problems can be
diagnosed, including with AI coding assistants, without exposing anyone's finances. See
[`docs/privacy-and-logging.md`](docs/privacy-and-logging.md).

## Building

You need JDK 25 and Maven 3.9 or later.

```
mvn -B verify
```

## Running the jar

`mvn -B verify` also produces one runnable jar with the web UI inside: `server/target/money-redux.jar`. Tagged
releases attach it as `money-redux-<tag>.jar` on the GitHub releases page. It needs only Java 25, on any OS. From
the repository root after a build:

```
java -jar server/target/money-redux.jar
```

For a downloaded release, use its file name instead (`java -jar money-redux-<tag>.jar`).

Double-clicking the jar does the same on a desktop where `.jar` files open with Java. Standalone mode starts the
server on a free loopback port and opens the app in its own window; closing the window stops the server. For a
household server, add `--mode=server` (settings: [`server/README.md`](server/README.md)).

The Money importer can already be run on its own: see [`importer/mny/README.md`](importer/mny/README.md).

## Licence

[MIT](LICENSE)

Microsoft Money is a trademark of Microsoft Corporation. This project is not affiliated with or endorsed by
Microsoft.
