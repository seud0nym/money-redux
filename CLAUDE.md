# money-redux

An open-source personal finance app built to replace Microsoft Money, keeping all of a user's Money history. Its
focus is recording and reconciling transactions, scheduled bills and cash-flow forecasting, and proper investment
tracking; budgeting is simple and secondary. It runs standalone on one PC or as a server for a household, with the
same code and data file in both. Decisions and their reasons: `docs/architecture.md`.

## Hard rules: privacy

The app handles decades of real financial data, and the people developing it test with their own. Treat these as
non-negotiable.

1. **Never read, print, log or commit real data**: a `.mny` or `.mbf` file or any copy, any database built from
   one, an app data file, or anything under `private/` or `data/`. `.claude/settings.json` and
   `.claude/hooks/guard_private.py` block the obvious ways. They are guards, not guarantees: do not work around them.
2. **Never run ad-hoc queries against real data to "see what's in it".** Diagnose from structure: table and column
   names, types, null patterns, flag bits, counts, Money ids.
3. **All logging goes through the typed event API** (`docs/privacy-and-logging.md`). No string interpolation of data
   into messages. Never log or return a raw exception message: library and SQL errors can echo values. Never log a
   file path or file name: Money file names often contain people's names.
4. **Tests and fixtures use synthetic data only**, with obvious canary strings. The canary test (no canary appears in
   any log or console output) must stay green. Never commit binary `.mny`, `.sqlite` or `.db` files, with one
   exception: synthetic sample `.mny` files under `importer/mny/src/test/resources/synthetic/`, each listed in its
   README. CI fails on a `.mny` anywhere else.
5. **If you need a real value to proceed, stop and ask the user** to run a command locally and paste back only
   non-private output (counts, ids, pass/fail). Never ask them to paste transactions.
6. Synthetic sample `.mny` files the user provides may be read directly. Keep them and their outputs outside the
   repo, under a directory named `synthetic/` (the privacy hook allows that path).

## Rules: data and behaviour

- **Money is integer cents.** Quantities, prices and rates are scaled integers with the scale in the column name:
  `_cents` (minor units), quantities `_e8` in the app and `_e6` in staging, prices `_e10` in the app and `_micros`
  in staging, interest rates `_e6`, exchange rates `_e12`. Never use floating point for money, in Java, SQL or
  TypeScript. Never multiply two scaled values in SQL: SQLite silently turns an overflowing integer product into
  a float. Do it in Java with exact arithmetic.
- **SQLite, `STRICT` tables, WAL mode**, one database file per user's books. The file must be on local disk.
- **Flyway migrations are append-only.** A migration that has reached `main` is never edited
  (`.claude/hooks/guard_migrations.py` enforces it); add a new one. Only the data-model stream writes migrations,
  and only from the confirmed schema design.
- **jOOQ** for all application SQL, using generated classes; never edit generated code.
- **Money import is read-only.** The importer copies the `.mny` file and opens the copy read-only; nothing is ever
  written to a Money file. It must refuse to run if the copy fails to open cleanly.
- **Unused Java code fails the build** (imports, locals, private members), in tests too. Name a variable that is
  needed but never read `_`, such as a lock held open by a `try`; do not suppress the warning.
- **Fail loudly.** Stop or report with counts; never swallow an error and continue.
- **No hard-coded user-facing text.** Web UI text goes through react-i18next keys; the server returns error codes
  with parameters, not English sentences. Format numbers, money and dates with `Intl`, by user locale and currency.
- **The API contract is the OpenAPI description** the server publishes; the web build generates its TypeScript
  types from it. Change the server first, then the web code.

## Layout

| Path | What |
|---|---|
| `pom.xml` | Maven parent: Java version, dependency and plugin versions, module list |
| `common/` | Shared Java module: the privacy-safe typed logging API (`Log`, `Ident`, `Exceptions`, `LogCode`, `LogField`); every module logs through it |
| `importer/mny/` | Microsoft Money importer (Java, Jackcess): raw archive and target-neutral staging database. `README.md`, `docs/money-notes.md` (verified Money facts), `docs/staging-schema.md` (output contract), `schema/` (staging SQL and tests) |
| `server/` | Java, Javalin, jOOQ, Flyway: the app server and JSON API. `README.md` |
| `web/` | React, TypeScript, Vite, Mantine: the UI, built by the server's Maven build and served by it. `README.md` |
| `packaging/windows/` | The Windows installer: `jpackage` options and the build script |
| `docs/` | `architecture.md` (decisions), `privacy-and-logging.md` (logging rules) |
| `.claude/` | Shared Claude Code settings, hooks, agents and commands |
| `AGENTS.md` | Rules for other coding agents (Copilot, Codex): privacy, and which checks to run where memory is short |

Further importers (other apps, QIF, OFX) go beside `mny` under `importer/`.

## Commands

Requires JDK 25, Maven 3.9 or later and Node (the version in `web/.nvmrc`; `-Dweb.skip=true` skips the web build) (and Python 3 for the schema tests and the Claude Code hooks).

```
mvn -B verify                                     # build and test everything
mvn -B verify -pl importer/mny -am                # one module
mvn spotless:apply                                # format Java (google-java-format); CI runs spotless:check
for t in importer/mny/schema/tests/test_schema*.py; do python3 -I "$t"; done   # staging schema tests, 100/100
python3 -I .claude/hooks/test_hooks.py            # privacy hook self-test
```

Importer: `java -jar importer/mny/target/importer-mny.jar extract --money <file.mny> --out <dir>` (see
`importer/mny/README.md`; run from the repo root so logs land in the ignored `logs/`).

## How work is done

- **One GitHub issue, one branch, one small PR.** Use `/issue <number>`. `main` is protected; never push to it.
- **Plan the next sessions with `/next`.** It lists ready issues (all blockers closed) and suggests a model and effort.
- **Agents** in `.claude/agents/`:
  - `test-runner` (Haiku): runs builds and tests and returns a short summary. Use it instead of running `mvn` in
    the main session.
  - `test-writer` (Sonnet): writes tests from acceptance criteria before the implementation.
  - `privacy-auditor` (Sonnet): reviews every diff before a PR.
  - `schema-steward` (Sonnet): reviews every migration, table or staging-schema change.
- **Model choice** follows the issue's label: `model:opus` for the data model, import mapping, money arithmetic
  (loans, forecasts, holdings), the register grid and anything ambiguous; `model:sonnet` for well-specified
  endpoints, screens and tests.
- Greptile reviews every push. CodeRabbit allows one review an hour across all repos, so `/issue` requests it once
  per PR, after Greptile shows 5/5, and never re-requests it after fix commits (Greptile reviews those). Codex
  reviews when the user triggers it. Address each reviewer's comments or explain why not.
- Record each newly verified Money fact in `importer/mny/docs/money-notes.md`, marked as verified on a real file
  or a synthetic sample.

## Status

The app works end to end, standalone (jar and Windows installer) and as a server (container image): Money import and
re-import, an encrypted book with backups, accounts, the register, bills and the forecast, investments, the Home page
and the server-mode sign-in. Not built yet: reconciliation, budget screens, reports, and the import of currencies and
exchange rates. The GitHub milestones hold what comes next; `README.md` tells users what works now.

To release: set the version in every `pom.xml` and in `web/package.json` and its lock file, then tag a candidate
(`v1.2.3-rc.1`), check its installer by hand, and tag `v1.2.3`. `.github/scripts/check-tag.sh` refuses a tag that does
not match the version.
