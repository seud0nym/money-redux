# web

The UI: React, TypeScript, Vite, Mantine, react-i18next, TanStack Query. A single-page app, installable as a PWA
(later), served by the server in both standalone and server mode.

## Build

`server/pom.xml` runs the web build, so `mvn -B verify` builds everything: after the server compiles it runs
`npm ci` and `npm run check` (Prettier, API type generation, ESLint, `tsc`, Vitest), and at `prepare-package` runs
`npm run build` and copies `web/dist` into the server jar under `/web`. `-DskipWeb=true` skips all of it. Node comes
from `.nvmrc` (use nvm, fnm or `actions/setup-node`); npm is the package manager.

## Working on the UI

```
mvn -B compile -pl server -am   # once, and after any API change: writes the OpenAPI description
cd web
npm ci
npm run dev                     # Vite on :5173, proxying /api to a server on 127.0.0.1:8080
npm run check                   # format check, generate types, lint, type check, tests
npm run format                  # Prettier
```

## API types

`npm run gen:api` turns the server's OpenAPI description into `src/api/schema.d.ts` (never committed, never edited).
By default it reads `server/target/classes/openapi-plugin/openapi-default.json`; set `OPENAPI_SPEC` to a file or a
URL (for example `http://127.0.0.1:8080/api/openapi.json`) to read another. `src/api/client.ts` is a typed
`openapi-fetch` client; `src/api/queries.ts` holds TanStack Query options. Change the server first, then this code.

## Text and i18n

No hard-coded user-facing text: every string is a key in `src/i18n/locales/en.json`, used with `useTranslation`.
ESLint's `i18next/no-literal-string` fails the build on literal JSX text (tests are exempt). Open the app with
`?lng=pseudo` to see the pseudo-locale, which accents and lengthens every string so untranslated text stands out.
Numbers, money and dates go through `Intl` by the user's locale and currency, never `toFixed` or string building.

## Layout

| Path                            | What                                                                             |
| ------------------------------- | -------------------------------------------------------------------------------- |
| `src/main.tsx`, `Providers.tsx` | Entry; Mantine, TanStack Query and router providers                              |
| `src/App.tsx`, `pages/`         | Routes and pages                                                                 |
| `src/components/`               | App shell: header (logo from `docs/brand/`, colour-scheme switch) and navigation |
| `src/theme.ts`                  | Mantine theme from the brand colours                                             |
| `src/i18n/`                     | i18next setup, English catalogue, pseudo-locale                                  |
| `src/api/`                      | Generated types, API client, queries                                             |
