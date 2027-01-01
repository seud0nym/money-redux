# Privacy and logging

Goal: an AI coding assistant (or a person reading a pasted log) can diagnose and fix problems without ever seeing
payees, memos, amounts, balances, account names, file names or any other financial or personal content.

## What may appear in logs and errors

Only these, as typed fields:

- an event code from a fixed enum, for example `extract.table_read`, `transform.txn_skipped`, `load.apply_failed`
- table and column names (they come from Money's schema, not from user data)
- Money ids (`htrn`, `hacct`, ...): internal integers
- counts and durations
- an enum reason code, for example `EXCLUDED_FLAG`, `MISSING_ACCOUNT`, `SPLIT_SUM_MISMATCH`
- an exception class name and the pipeline step where it happened
- structural descriptions of a row (see below)

## What must never appear

Payee names, memos, categories or account names, amounts, balances, dates beyond year, account numbers, file names and
paths (the Money file name contains personal names), passwords, raw exception messages, SQL with bound values, raw
rows, and hashes of data values (amounts and dates are low-entropy, so such hashes can be reversed).

An error's parameters go only to the client that sent the request and are never logged. They follow the same list, with
one exception: `TXN_RECONCILED` carries the dates of the statements to name in its question.

## Sensitive columns

These app database columns are never logged, never in an error parameter, an index, a view or a query predicate, and
never exported in clear (`docs/schema-design.md`, D11):

- `account.account_number_secret` (and staging's `account_number_full`): the full account number (opt-in), as an
  envelope. Returned only by `GET /api/accounts/{uid}/number`.
- `account.account_number_last4` (and staging's column of that name): shown in the UI and used for download matching, but never logged.
- `loyalty_program.member_number`: a membership number the user enters (never imported). Stored as text, not an
  envelope; shown in the UI, never logged.
- `book.mny_file_identity` (and staging's `meta.source_file_id`): the SHA-256 of Money's own id for the file. Same rules as the
  next one.
- `book.mny_identity` (and staging's `meta.source_identity`): the SHA-256 of the Money file's 4-byte salt. Hashing
  does not hide the salt (it has only 2^32 values), and files that share the salt share the key that scrambles their
  account numbers (`importer/mny/docs/money-notes.md`). Compared in Java on a re-import only; never logged, never in
  an error parameter or API response.

## Mechanism

1. **Typed event API only, from `common/`.** `common/` (package `io.github.seud0nym.moneyredux.common.log`) is the only
   logging API: `Log`, `Ident`, `Exceptions`, and the `LogCode` and `LogField` interfaces. A module declares its own
   events and fields as enums implementing them (the importer's `Code` and `Field`); it never writes to the console or
   a file any other way. `log.event(Code.X).with(Field.Y, value)...emit()`. Each code declares which fields it accepts, and each
   field has a declared type that is a number, an enum or a table/column name. There is no way to pass a free string.
2. **Exceptions are wrapped at module boundaries.** Catch, then log the class name, the step and the ids involved.
   Do not call `getMessage()` / `.message` and do not log stack traces that include message text. Library errors
   (Jackcess, SQLite, JDBC, the HTTP layer) can echo values. What ends a thread of the server is logged in the same way
   (`server.thread_failed`), as Java itself would print the message.
3. **Rows are described by shape.** A problem row is logged as: column names with type, null or non-null, string length
   bucket (0, 1-8, 9-32, 33+), integer digit count, and flag bits. For example: `htrn=1234 hcat=NULL amt=int(5 digits)
   grftt=0x100`. That is usually enough to find a mapping bug.
4. **Verification reports carry counts and pass/fail.** A balance mismatch is logged as the account's Money id, the
   sign of the difference and its digit count. The exact difference goes into the private report below.
5. **Two outputs.**
   - `logs/` is safe by construction. This is what an assistant may read and what may be pasted into chat.
   - `private/report.txt` holds the full detail (exact differences, names) for the user to read themselves. It is ignored by
     git and denied to Claude Code by `.claude/settings.json`. The private directory is created 0700; an existing one
     that grants any access to group or others (read, write or traversal), or is owned by another user, stops the run before any work
     (`reason=PRIVATE_DIR_PERMISSIONS`). The report is written to a temporary file created 0600 and opened in one call
     that refuses an existing file or symlink, then renamed into place. On Windows both have an ACL for their owner alone
     instead, and a drive that can keep neither is refused (`docs/architecture.md`, Importer output files).
6. **Secrets.** The Money password comes from an environment variable or a prompt, never from an argument or a file in
   the repo, and is never logged. Nor are the names, passwords and session tokens of the people who sign in to a server,
   the first account's code and the one for books that nobody may open, or anything an OIDC provider sends (the `sub`, a code, a token, an error text) and the
   client secret (`docs/architecture.md`, Sign-in): none is in a log, or in an error's parameters.
7. **The list of books.** `books.json` in the data folder holds the books' names, ids and places, who may open each and
   who used which last (by an account's random id, its name in lower case, or an OIDC `sub`), and the `sub` and name of
   everyone who has signed in through OIDC (`docs/architecture.md`, Several books). None of it is in a log, or in an
   error's parameters. `GET /api/books` gives the names and ids of the books one may open, never a place, but
   in standalone the folder of a book outside the data folder (`folder`, or `newBookFolder` while it is still to be
   made), as does `GET /api/file-choices/{id}` for one the user has
   just chosen. No answer has the name of a book's file, and no request can name a path;
   `GET /api/books/{id}/people` gives people's names, with ids made for it. The code in `books-code.txt` is in no log
   either.

## Enforcement

- **Canary test.** Synthetic fixtures contain obviously fake canary values in every text and numeric field (for example
  payee `CANARY_PAYEE_7f3a`, memo `CANARY_MEMO_91bc`, amount `98765.43`). The test runs the whole pipeline, including
  deliberately triggered failures of every kind, and fails if any canary string appears in any log line, console output
  or exception text.
- **Lint rule.** Direct use of `System.out`, `System.err`, `console.log`, `print` and `printStackTrace` is forbidden in
  pipeline code; use the logger. CI fails on it.
- **Repro tool** (`tools/`). Given a Money id and table, it emits a synthetic row with the same structure (types, nulls,
  flag bits, length buckets) and fake content, so a bug can be reproduced without real data.

## Limits

This protects the logs, not the file. An assistant with shell access could still run a query against the Money file if
it chose to. The mitigations are: keep the file outside the repo, keep the deny rules in `.claude/settings.json`, leave
permission prompts on, and read what is being run. A few bugs, such as odd text encodings, may need a redacted example
from the user.

It also does not cover a reverse proxy's access log. The app's own logging does not record search text, but a proxy
normally writes the full request address by default. Searches put payee names and memo words in the `?q=` query string,
so a proxy access log can hold them. Configure the proxy to omit the query string; the server setup notes show an nginx
format that uses `$uri` instead of `$request_uri` ([README](../README.md), [server
README](../server/README.md)).
