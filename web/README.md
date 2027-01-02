# web

The UI: React, TypeScript, Vite, Mantine, react-i18next, TanStack Query and Router (`react-router-dom`). A
single-page app served by the server in both standalone and server mode. (PWA install comes later.)

Node: the version in `.nvmrc`; package manager: npm.

## Build

The Maven build runs it (`mvn -B verify`): after the server compiles, `npm ci`, `npm run build` (generate API types, type
check, bundle), `npm run lint` and `npm test`, then copies `dist/` to `/web` on the server's classpath.
`-Dweb.skip=true` skips all of it; `-Dweb.check.skip=true` skips only the lint and tests, which CI runs in a job of
their own.

A production build embeds the commit Maven recorded (`server/target/classes/git.properties`), which the About page
compares with the server's. The API client also sends it with every request, and the server refuses a write from another
build (`server/README.md`, Web app version). A raw `fetch` that changes data must send it too (`src/api/webBuild.ts`), and
the sign-in and the book the window shows (`sessionHeaders` in `src/api/session.ts`, `bookHeaders` in
`src/api/whichBook.ts`). What the browser stores for a book goes under a name of its own (`bookKey`).

| Script                 | What                                                                                                                                                                                                                                                                                   |
| ---------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `npm run generate:api` | Writes `src/api/schema.d.ts` (not committed) from the server's OpenAPI description: by default `server/target/classes/openapi-plugin/openapi-default.json`, written by the server's Java compile; or set `OPENAPI_JSON` to a file or the URL of a running server's `/api/openapi.json` |
| `npm run build`        | Generate, type check, `vite build`                                                                                                                                                                                                                                                     |
| `npm run dev`          | Vite dev server; `/api` is proxied to `MONEYREDUX_DEV_API` (default `http://127.0.0.1:8080`)                                                                                                                                                                                           |
| `npm run lint`         | ESLint and Prettier check (`npm run format` fixes formatting)                                                                                                                                                                                                                          |
| `npm run test:layout`  | Layout tests in a real browser (`*.browser.test.tsx`), which jsdom cannot do. Once: `npx playwright install chromium`. CI runs them; the Maven build does not                                                                                                                          |
| `npm test`             | Vitest and Testing Library                                                                                                                                                                                                                                                             |

Run `mvn -B compile -pl server -am` once (or point `OPENAPI_JSON` at a running server) before the first `npm run build`.

## Conventions

- **No hard-coded text.** UI text is `t('key')` from `src/i18n/en.json`. ESLint fails on JSX text and on text attributes
  (`aria-label`, `alt`, `title`, `placeholder`, `label`, `description`) written as literals.
- **Pseudo-locale.** Open the app with `?lng=pseudo` to see every catalogue string accented and padded
  (`[Wélcömé ~~]`); anything shown plain is hard-coded or missing from the catalogue.
- **API.** Call the server through `src/api/client.ts` (typed from the generated schema) inside TanStack Query hooks.
  Change the server first; the types follow from the build.
- **Brand.** The logo and favicon are read from `docs/brand/` through the `@brand` alias; nothing is copied.
- **Money.** Never floating point; format with `Intl` by user locale and currency.
  Quantities and prices arrive as strings of digits: use `BigInt`, never `Number` (`docs/architecture.md`, Large numbers).
