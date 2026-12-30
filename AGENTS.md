# AGENTS.md

For Copilot, Codex and other coding agents. Read [`CLAUDE.md`](CLAUDE.md) first: its privacy, data and behaviour rules
apply to every agent. Its hooks, agents and slash commands work only in Claude Code, so skip those. Where the two
differ on **which checks to run**, follow this file.

## Privacy: nothing here stops you, so be careful

Claude Code has hooks that block private files. You do not, so keep to these yourself:

- Never open, search, list, copy, print or commit a `.mny` or `.mbf` file, an app data file or database, a key file
  (`*.keys`), a backup or export (`*.age`), `books.json`, `books-code.txt`, `sign-in.json`, `sign-in-code.txt`, a copy
  of any of these under another name (such as `*.rekey`, `*.replaced-*` or `*.set-aside-*`), a Java crash file
  (`crash/`, `hs_err_pid*`, `replay_pid*`), a core or heap dump, or anything under `private/` or `data/`. The only
  `.mny` files you may read are the samples in `importer/mny/src/test/resources/synthetic/` and synthetic samples the
  user gives you, kept outside the repository in a directory named `synthetic/`. Leave ignored files out of searches.
- Log only through the typed event API in `common/`, and never a data value, file name or path. Never log a raw
  exception message or return one from the API (`docs/privacy-and-logging.md`).
- Use only made-up data, with canary strings, in tests. If you need a real value, stop and ask the user.
- Never edit a Flyway migration that is already on `main`, or generated code.

## Checks: run the least that covers the change

**Do not run `mvn verify`, `mvn install`, `mvn clean` or a whole test suite** unless the user asks. CI runs everything
on each pull request. Run the row that fits, once, when the change is finished. After a failure, re-run only what
failed.

| Changed | Run |
|---|---|
| Documentation only | Nothing |
| Java | `mvn spotless:apply`, then the related test classes |
| Web | In `web/`: the related test files, the type check, and ESLint and Prettier on the changed files |
| The API (a handler or its `@OpenApi`) | The Java row, then the web row |
| `.claude/hooks/` | `python3 -I .claude/hooks/test_hooks.py` |
| The staging schema | `for t in importer/mny/schema/tests/test_schema*.py; do python3 -I "$t"; done` |

### Java

Always run `mvn spotless:apply` from the repository root after changing Java, before testing and committing: CI fails on
unformatted code.

```bash
mvn -B -ntp spotless:apply
mvn -B -ntp test -pl server -am -Dweb.skip=true -Dsurefire.failIfNoSpecifiedTests=false -Dtest='FirstTest,SecondTest'
```

- Name every class you need in one command. Each Maven run spends about 25 seconds on compiling and generating code
  before the first test. `-Dtest='SomeTest#someMethod'` runs one method.
- For the importer use `-pl importer/mny`, and for the logging module `-pl common`.
- Keep `-am` (the module needs the others) and `-Dweb.skip=true` (otherwise Maven also builds, lints and tests the
  web UI).
- To check only that the code compiles, with no unused code, use `-DskipTests` in place of `-Dtest`.

### Web

```bash
cd web
npx vitest run src/path/Changed.test.tsx
npm run typecheck
npx eslint src/path/Changed.tsx
npx prettier --write src/path/Changed.tsx
```

- Layout tests (`*.browser.test.tsx`) need a real browser, and `npx vitest run` skips them. After changing one, or the
  layout it covers, run `npm run test:layout -- src/path/Changed.browser.test.tsx`. Install the browser once with
  `npx playwright install chromium`. CI runs them all.
- Run `npm ci` only if `node_modules` is missing or `package-lock.json` changed.
- The type check generates the API types from the server's compiled OpenAPI description. If that is missing, or the API
  changed, first run `mvn -B -ntp process-classes -pl server -am -Dweb.skip=true` from the repository root.

## Many cores, little memory

Test runners start a process for each core, or nearly, so with many cores and little memory they run out of memory long
before they run out of cores. Set the number of processes from the memory, not the cores.

- **One build at a time.** Two Maven runs in one checkout overwrite each other's `target/`. Agents working at the same
  time need a git worktree each, and should still take turns to run tests.
- A few named Java test classes need no limits: Maven and its one test process use about 2 GB together.
- Never use `-DforkCount=1C` (one process for each core), which CI uses on small machines.
- Vitest starts nearly one worker for each core. When running more than a few files, add `--maxWorkers=6`.

If the user asks for the full tests, these suit about 8 GB of memory with an editor open:

```bash
JDK_JAVA_OPTIONS=-Xmx512m mvn -B -ntp test -pl server -am -Dweb.skip=true -DforkCount=4
cd web && npx vitest run --maxWorkers=6
```

| Full run | Processes | Peak memory |
|---|---|---|
| Java | 4 | 3.7 GB |
| Java | 6 | 4.7 GB |
| Web | 4 | 1.8 GB |
| Web | 6 | 2.6 GB |

Use 6 for Java only with nothing else large running. `-Xmx512m` limits the heap of Maven and of each test process; all
the tests pass with it. The figures were measured in December 2026; allow for growth.

## Finishing

In the pull request, list the checks you ran and leave the rest to CI. Do not tick a box for a check you did not run.
`privacy-auditor` and `schema-steward` are Claude Code agents, so leave their boxes unticked and say so.
