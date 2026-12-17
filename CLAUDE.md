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
| `server/` | Java, Javalin, jOOQ, Flyway: the app server and JSON API (not started) |
| `web/` | React, TypeScript, Vite, Mantine: the UI, built by the server's Maven build and served by it. `README.md` |
| `docs/` | `architecture.md` (decisions), `privacy-and-logging.md` (logging rules) |
| `.claude/` | Shared Claude Code settings, hooks, agents and commands |

Further importers (other apps, QIF, OFX) go beside `mny` under `importer/`.

## Commands

Requires JDK 25, Maven 3.9 or later and Node (the version in `web/.nvmrc`; `-Dweb.skip=true` skips the web build) (and Python 3 for the schema tests and the Claude Code hooks).

```
mvn -B verify                                     # build and test everything
mvn -B verify -pl importer/mny -am                # one module
mvn spotless:apply                                # format Java (google-java-format); CI runs spotless:check
for t in importer/mny/schema/tests/test_schema*.py; do python3 -I "$t"; done   # staging schema tests, 89/89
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
- CodeRabbit reviews every PR (`/issue` posts the comment that triggers it); Codex reviews when the user triggers
  it. CodeRabbit fixes its own findings (see below); address the other reviewers' comments or explain why not.
- Record each newly verified Money fact in `importer/mny/docs/money-notes.md`, marked as verified on a real file
  or a synthetic sample.

## CodeRabbit review comments

CodeRabbit reviews every PR and fixes its own findings with its Fix comments feature. Hand them back to it; do not
fix them yourself.

- Never edit code to address a review comment from `coderabbitai`, except in the fallback cases below.
- Keep accepted CodeRabbit threads open until the fix for each is confirmed: Fix comments skips resolved threads.
- To decline a CodeRabbit comment (out of scope, or wrong), reply with the reason and resolve its thread *before*
  triggering Fix comments, so CodeRabbit does not apply it.
- Trigger the fixes with one PR comment (REST, which works in local and cloud sessions):
  `gh api repos/{owner}/{repo}/issues/<pr>/comments -f body="@coderabbitai fix comments"`.
  To fix a single finding, post the same text as a reply in that review thread instead.
- Then wait, without pushing to the branch, until CodeRabbit either pushes its fix commit (the PR's head SHA changes)
  or replies that it applied no fixes; check every minute or two, for up to 15 minutes.
  - If CodeRabbit pushes a fix commit, pull it and verify which accepted findings it fixes. Reply to each
    confirmed thread and resolve it where the session can. Run the build and tests and report the result.
    If its commit breaks the build, say so; CodeRabbit delivers its fixes even when its own verification fails.
  - If CodeRabbit replies that CI follow-ups are enabled for the PR ("To use Fix comments, pause CI follow-ups and
    wait for the current task to stop first"), it has not refused: only one CodeRabbit task runs at a time. Post
    `@coderabbitai pause` as a PR comment, then wait for the running task to stop (its check on the head is no
    longer in progress; check every minute or two, for up to 15 minutes). If it stops, post
    `@coderabbitai fix comments` once more and wait as above. Once its fix commit is in, or that wait ends, post
    `@coderabbitai resume` so it reviews later pushes again. If the same reply comes back, treat it as a reply that
    it applied no fixes (next point). If the task is still running after 15 minutes, post `@coderabbitai resume`,
    leave the affected threads open, report the timeout, and ask the user how to proceed. Do not retry Fix comments.
  - If CodeRabbit replies that it applied no fixes, use the fallback below if the reply establishes that Fix
    comments cannot run for one of the listed reasons. Otherwise leave the affected threads open, report the
    reply, and ask the user how to proceed. Do not retry automatically.
  - If 15 minutes pass with no fix commit or reply, leave the affected threads open, report the timeout, and
    ask the user how to proceed. Do not retry automatically or treat the timeout as permission to fix them yourself.
  In every case, report each accepted finding that remains open and why.
- Never post `@coderabbitai autofix`: without `stacked pr` it turns on continuous, billed Autofix.
- CodeRabbit findings that are not in review threads (nitpicks and outside-diff comments in the review body) are not
  covered by Fix comments: list them in your report for the user instead of fixing them.
- Fix the code yourself only when Fix comments cannot run (the PR has merge conflicts: post
  `@coderabbitai resolve merge conflict` first; the PR is from a fork; CodeRabbit says Fix comments is disabled or
  rate-limited) or the user asks you to, and say which applied.
- Comments from human reviewers and other bots, and CI failures, are handled as usual.

## Status

Repo set up; the Money importer is moved in from the earlier `money-bridge` work and verified against a real
26-year Money file and synthetic samples. The app schema design is confirmed
(`docs/schema-design.md`). Next: the foundation (server and web skeletons, Flyway and jOOQ, CI for the web build),
then migrations from the design.
