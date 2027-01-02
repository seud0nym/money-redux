# Architecture and decisions

One Java application and one web UI run in two modes, with the same code, UI and database engine in both.

| Mode | Runs on | Binds | Data |
|---|---|---|---|
| Standalone | One PC (Windows, Linux or macOS) | `127.0.0.1` only | SQLite file in the user's folder |
| Server | Container or LXC on a home server | The household LAN only, with a sign-in (local accounts, and optionally an OIDC provider: Sign-in, below) | SQLite file on the server's local disk |

Moving from standalone to server is a backup restored on the server (`README.md`).

## Decisions

| Topic | Decision | Why |
|---|---|---|
| Backend | Java 25 LTS, Javalin, JSON API | Compile-time checking; the Money importer is already Java |
| API contract | OpenAPI description published by the server; the web build generates TypeScript types from it | A breaking API change fails to compile instead of failing at runtime |
| Frontend | React + TypeScript + Vite single-page app, installable as a PWA | Largest ecosystem and data-grid libraries; widely known by contributors |
| UI libraries | Mantine (components), TanStack Table and Virtual (register), TanStack Query (API data), Apache ECharts (charts) | Polished defaults and responsive layout; a virtualised register for tens of thousands of rows |
| Icons | Tabler Icons (`@tabler/icons-react`, MIT): each icon imported by name, so the bundle holds only those used, and nothing is fetched at run time | One maintained set with a consistent stroke style, under the project's licence, and the set Mantine's own examples use |
| Database | SQLite in both modes, `STRICT` tables, WAL mode | One file to back up and move; one engine to test |
| Data access | jOOQ with code generated from the Flyway migrations, behind a data-access layer | Queries checked at compile time; a later Postgres option stays contained |
| Backup | A full backup is one `age` file with its own password, holding the book's file and, when the book is encrypted, its key file; a restore checks all of it before it replaces a book, and keeps the replaced one: a locked one for good, an open one until the next such restore. Server mode asks for the open book's password (schema design D13; built, #277, #375) | One file to keep elsewhere, readable without the app by any `age` tool; neither a bad backup nor a restore costs the live book |
| Portability | Versioned export format: a zip of JSON, one file for each table, in an `age` file with its own password. A restore takes it like a backup (schema design D13; built, #374) | No lock-in, the path to any future database |
| Amounts | Integer cents; quantities and prices as scaled integers | No floating-point money |
| Money scale | A currency's minor units are the book's `currency.minor_units` (ISO 4217), served by `GET /api/currencies`; the web shows and reads every amount at that scale, never at the digits `Intl` reports (Money scale, below) | `Intl`'s digits are a display custom that differs from ISO for some currencies and between browsers |
| Large numbers | In the API, a quantity or price (`E8`, `E10`) is a string of digits; every other integer is a JSON number, at most 2^53 - 1 (Large numbers, below) | A browser reads a JSON number as a double, which silently loses digits beyond that |
| Money import | `importer/mny`: copy, open read-only, raw archive of every table, target-neutral staging database | Nothing is lost; the staging model is documented and verified |
| Standalone window | Opening the app starts the local server and opens Edge in app mode (`msedge --app=...`); Chrome or Chromium in app mode on Linux and macOS, each with its own profile, started with extensions and sync turned off (`--disable-extensions`, `--disable-sync`) and the browser's password manager turned off by seeded preferences (so a Money file's password is never offered for saving); a profile made by an earlier launch is deleted and made again once, marked with the launch-settings version. The launch that starts the server prepares the profile, whether or not a browser is installed yet; a second launch only checks the mark and opens no window without the current one (`PROFILE_NOT_PREPARED`), because a browser may be using the profile (issue #264). No default-browser fallback (Standalone security). No tray icon. A launch that fails shows why in a small window of the app's own (Java's Swing), on every system, since one started from an icon has no console: without a browser it names the one to install, and for any other reason it points at the log folder. It shows no path, file name or exception text, and nothing at all with `--open-window=false` or without a screen. The web UI is not running then, so its text is in a Java resource bundle (`messages/standalone.properties`), not react-i18next (issue #217) | Looks like a desktop app, ships nothing extra |
| Standalone lifetime | Each window holds a WebSocket to the server (also used to push changes in server mode). When the last one closes and none reconnects within a 10–30 second grace period, the server shuts down cleanly. A second launch finds the running instance through a lock file and, on Windows, brings its open window forward, or opens one if none is open; `--new-window=true` opens another on purpose, and on Linux and macOS a second launch always does (issue #541). The installed app's window and shortcuts share one AppUserModelID, so the window shows under the pinned icon | Works with any browser; handles reloads, several windows and sleep |
| Distribution, in order | 1. Container image, used from a browser or PWA. 2. The jar, on any OS with Java 25. 3. Windows installer (`jpackage`), unsigned at first | Covers every OS with no signing cost; Windows signing through SignPath Foundation, and macOS packages, when there is demand |
| Internationalisation | Foundations in v1, English only: react-i18next with a lint rule against hard-coded text; `Intl` formatting by locale and currency; locale-aware amount entry; error codes from the server; financial-year start and first day of week as settings; per-locale starter categories; a pseudo-locale for development | Cheap from the first component, costly to retrofit |
| Configuration | Command-line flags, then `MONEYREDUX_*` environment variables, then an optional `money-redux.properties`, then defaults. Standalone by default; the container sets server mode. Data: the per-user app-data folder (`%LOCALAPPDATA%\MoneyRedux`, `~/Library/Application Support/MoneyRedux`, `$XDG_DATA_HOME/money-redux`, which is `~/.local/share/money-redux` if unset; the `money-redux` folder that early builds used on Windows and macOS is not read or migrated: Data folder, below), `/data` in the container; one file per set of books, logs in their own folder. In both modes the data folder must be private to its owner (Data folder, below) | One typed config class, no library |
| Standalone security | Binds `127.0.0.1` on a random free port; a per-launch random token set as a cookie when the window opens; `Host` header checked; and a request that can change data (any method but `GET`, `HEAD` and `OPTIONS`) or a WebSocket upgrade is refused with `ORIGIN_NOT_ALLOWED`, before any route runs, unless it comes from the window's own origin, port included (issues #126, #293; the rules are under Origin in Server mode access). The window is always an app-mode Edge or Chrome/Chromium with its own profile, which loads only this app (no extensions, so none can open a welcome page in another window, and no sync, so a signed-in Microsoft account installs nothing; issue #245); with neither installed the launch stops with `standalone.failed` (`NO_BROWSER`, exit code 3) instead of opening the default browser (issue #60) | Stops other local users and web pages from calling the API. A cookie is scoped by host, not port, so a profile that also visits other sites would send the token to any other service on loopback, where another local user could read it. `SameSite=Strict` alone does not separate ports: a page on another port of the same loopback host is same-site, so the browser sends the cookie with its requests, and without the origin check such a page could lock the book, which needs no CORS preflight |
| Server mode | `0.0.0.0:8080`, TLS from a reverse proxy, from the app itself, or from both when the proxy is on another machine (TLS in the app, below; the app's own is not built yet), forwarded headers trusted only from configured proxies; the app itself refuses clients outside the household network (Server mode access, below), and everyone it admits signs in (Sign-in, below) | Two layers: a network rule set wrongly, or a program on a household device, does not open the books by itself |
| Server and standalone stop | SIGINT or SIGTERM wakes the main thread, which stops the HTTP server, the windows, imports and the book (its checkpoint), logging any failed step and running the rest, then exits 0, or 1 if a step failed. The signals are taken with `sun.misc.Signal`, through reflection because javac's warning for it cannot be suppressed. Any other JVM shutdown runs the same steps in a hook, with the JVM's own status; a JVM that will not hand the signals over (`-Xrs`) logs `server.stop_signals_unhandled` at start (issues #166 and #225; standalone runs its own shutdown, the same one as an idle stop, and takes the lock file's release with it. A stop while standalone is still opening the book ends the start at once with status 1, and the operating system releases the lock; from the moment the book is open, a stop runs the shutdown, issue #242) | A service manager or container sees a failed shutdown. `System.exit` from a shutdown hook blocks, and `Runtime.halt` skips the other hooks, such as the importer's, which deletes its copy of a Money file |
| Tooling | Spotless with google-java-format; npm with `.nvmrc`; Prettier and ESLint; Vitest with Testing Library; shared privacy-safe logging in `common/` | One style and one logging API across modules |
| Test data | Synthetic `.mny` samples may be committed, only under `importer/mny/src/test/resources/synthetic/`, each listed in its README; CI fails on a `.mny` anywhere else | Real end-to-end import tests in CI without any risk to real data |
| Book encryption | The book file encrypted with SQLCipher 4 through sqlite-jdbc-crypt, by default for new books; its data key is wrapped by an Argon2id password key in a key file beside the book, and the recovery key is the data key itself. The server starts locked and unlocks in the app window or browser, or in server mode from an optional machine key file (schema design D18; built: the driver and the key at open, #270; the key file and recovery key, #271; standalone unlock and setup, #272; encrypt, remove, rotate and change password, #274; server-mode unlock over TLS and the machine key file, #273; a new book protected with the Money file's password, #266) | Importing a password-protected Money file must not leave the history less protected than it was in Money; owner-only permissions do not protect a backup or a stolen disk |
| Several books | A list of books, kept outside them. Standalone has one open at a time, from anywhere on the PC. A server has several open, only from its data folder and the place `book-file` names, and each lists who may open it (Several books, below; decided in issue #494, partly built) | Private and shared books on one household server, and more than one set of books on a PC |
| Re-import | Re-importing the Money file applies only changes and puts the accounts that came from it back to what it says: Money wins for its rows, and entries and statements made in the app in those accounts are removed once the user confirms (schema design D15) | Lets a user keep using Money while trying money-redux |
| Licence | MIT | Simple for users and contributors |

## Server mode access

Decided in issue #81, for v0.1, which had no sign-in. The rules stay now that there is one (issue #437).

- **Audience.** One household on its own LAN, optionally behind a reverse proxy on that LAN that adds TLS. Never
  the internet: not by a published port, a port forward or an internet-facing proxy. Remote use goes through the
  household's VPN.
- **The rules below come first, then the sign-in.** Whoever they let in must also sign in, except for the web app's own
  files and the routes that sign in (Sign-in, below).
- **The app enforces the network boundary itself**, on every request (the API, the WebSocket and the static UI),
  before any route runs, with a 403 error code:
  - The client is the connection's peer. A peer in `trusted-proxies` (none by default) must send
    `X-Forwarded-For`, and the client is the rightmost address in it that is not itself a trusted proxy. A peer that
    is not trusted but sends `X-Forwarded-For`, `Forwarded` or `X-Real-IP` is refused (`PROXY_NOT_TRUSTED`): it is
    a proxy nobody configured, and every request through it would look local.
  - The app trusts what a trusted proxy says, so a trusted proxy must **append** the address it saw the request
    come from to `X-Forwarded-For` (nginx `$proxy_add_x_forwarded_for`; Caddy and Traefik by default), never relay
    the client's own header unchanged or replace it with a client-supplied value. `trusted-proxies` lists only the
    proxies' own addresses, never a range that holds clients: a client at a trusted address can name any address
    it likes. Every proxy between the client and the app is listed: an unlisted one inside an allowed network is
    taken for the client.
  - A client outside `allowed-networks` is refused (`CLIENT_NOT_ALLOWED`). The default is loopback, the private
    IPv4 ranges (10/8, 172.16/12, 192.168/16), IPv4 link-local, and IPv6 unique-local and link-local. A LAN that
    uses global IPv6 addresses lists its prefix. The default checks the kind of address, not the household: it
    works with no setting, but serves any guest, IoT or other private network routed to the server. So either the
    household network is the only one that can reach the port, or `allowed-networks` names the household's own
    ranges. The docs say so where the default is described.
  - The `Host` must be an IP literal, a single-label name (`nas`), a name under `.local`, `.home.arpa` or
    `.internal`, or one listed in `allowed-hosts`, else `HOST_NOT_ALLOWED`. This stops DNS rebinding: a page on
    another site whose name is made to point at the server sends its own name. A proxy that replaces `Host` must
    then refuse unexpected names itself, pass `Host` through, or send the browser's name in `X-Forwarded-Host`.
    A trusted proxy's `X-Forwarded-Host` gets the same check and must hold one name; from any other peer it is
    ignored.
  - **Origin** (issue #173). A request that can change data (any method but `GET`, `HEAD` and `OPTIONS`) and every
    WebSocket upgrade must come from the app's own origin, else `ORIGIN_NOT_ALLOWED`. A page on another site, open
    in a household member's browser, can otherwise send a *simple* request (a form post, the multipart import
    upload) to an address it guesses: it needs no CORS preflight, so it reaches the server and runs. Browsers
    always send `Origin` on such requests and on WebSocket upgrades, and a page cannot change it.
    - `Origin` must equal the app's own origin, scheme, host and port, ignoring case. The host and port are the
      `Host` the browser sent, or a trusted proxy's `X-Forwarded-Host`: a proxy that rewrites `Host` (nginx's
      default) must send `X-Forwarded-Host` or pass `Host` through, with the port the browser used (nginx
      `$http_host`, not `$host`). The scheme is the connection's (plain HTTP), or a trusted proxy's
      `X-Forwarded-Proto`: a proxy that adds TLS must send it (nginx `$scheme`; Caddy and Traefik by default).
      Otherwise the app's own writes are refused. The scheme matters because a browser omits a default port:
      a page at `http://nas` (port 80) and the app at `https://nas` (port 443) both send `Host: nas`. A trusted
      proxy's `X-Forwarded-Proto` must hold one value; from any other peer it is ignored. No `allowed-origins`
      setting: the origin follows from the name the browser used, which the `Host` check already limits.
    - `Origin: null` (a sandboxed frame, a `data:` URL, a `no-referrer` policy) is accepted only with
      `Sec-Fetch-Site: same-origin`.
    - **No `Origin` is accepted**, unless `Sec-Fetch-Site` says the request crosses origins. Browsers send
      `Origin` on every request this check covers, so a request without one comes from a client that is not a
      browser (curl, a script); such a client could send any `Origin` it liked, so refusing it would protect
      nothing, and the network checks above already apply to it. The WebSocket follows the same rule. Such a client needs a
      session like any other (Sign-in, below).
    - Standalone checks its data-changing requests and its WebSocket upgrade by the same rules (issue #293), after
      its `Host` check and before its token. There too a request with no `Origin` is accepted, but it needs the
      token: a second launch, which is not a browser, asks the running server for a launch code this way.
    - Reads (`GET`) are not checked: a page on another site cannot read the response, as the server sends no CORS
      headers, and JSON writes already need a preflight (`application/json`). The session cookie needs this check
      too: `SameSite` ignores ports.
- **Secrets only over TLS or loopback** (schema design D18.5, issue #273). Every route that carries a password or a
  key, and every import of a Money file (issue #345), answers 403 `SECRET_NEEDS_TLS` unless the client is loopback or
  the request came through a trusted proxy that reports `X-Forwarded-Proto: https`; from any other peer that header is ignored. The app serves plain HTTP and
  cannot see the hop from the proxy, so `trusted-proxies` lists only a proxy on the same host (loopback, or a
  container network on that host); a proxy on another machine needs a protected link to the app (a VPN, or TLS
  between them), which the operator provides. The opt-out `allow-plain-secrets=true` comes from the flag or the
  environment only, never the properties file, and logs `server.plain_secrets_allowed` at every start.
- **Limits.** The app sees only the last hop's address. A NAT, port forward or proxy in front that is not listed as
  trusted, and that hides the client's address without adding a forwarding header, makes outside requests look
  local. The Origin check stops cross-site writes from a browser, not a program on a household device, which can
  send any request the network rules admit; the sign-in stops that one.
- **The default bind stays `0.0.0.0:8080`**, which a container needs: the network rules, not the bind, decide who is
  served.

## TLS in the app

Proposed in issue #279, **not confirmed yet**. Not built either: the settings and the listener (#764), the connection's
scheme in the rules above (#765), certificate reload (#766), and the end of `allow-plain-secrets` (#767). Until each is
built, the rules above stand as they are.

The rule for secrets (above) already refuses a password or a key over plain HTTP, but `allow-plain-secrets` turns it off,
and the app cannot check the link from a proxy: it takes the proxy's word, and the docs ask the operator to protect
that link. The rule also makes a proxy necessary for any household that signs in from another device.

| Option | For | Against |
|---|---|---|
| A. No change: TLS only from a proxy | Nothing to build; a proxy such as Caddy also gets and renews the certificate | The link from a proxy on another machine stays the operator's to protect, and the app cannot tell when it is not; without a proxy, no other device can sign in unless the rule is turned off |
| B. Optional TLS in the app, from certificate and key files | No proxy needed; a proxy on another machine can reach the app over TLS, and with TLS on nothing reaches it any other way; the web server the app uses (Jetty) has it, so no new dependency | Settings, file checks and certificate reload to build and keep; the operator still needs a certificate that the household's browsers trust; `allow-plain-secrets` still turns the rule off |
| **C. B, and TLS required for secrets when no trusted proxy is configured** | As B, and no setting turns the rule off | As B, without the last point; trying the container on one PC needs a certificate or a proxy too, as its requests do not come from loopback |

**Proposed: C.**

- **Every route that carries a secret needs one of three things:** a loopback client, a connection over the app's own
  TLS, or a trusted proxy that reports `https`. `allow-plain-secrets` is removed. A server that still has it turned on
  refuses to start and names it, so that an upgrade does not end in a sign-in refused with no cause shown.
- **A server with neither TLS nor a trusted proxy still starts,** for use on the machine itself, and logs a warning that no
  other device can sign in.
- **Two settings, both or neither,** in server mode only: `tls-certificate-file` (PEM, the server's certificate first,
  then the chain) and `tls-key-file` (PEM, not encrypted: PKCS #8, PKCS #1 or SEC 1, since certificate tools differ in
  which they write). They are ordinary path settings, and like every path are never logged.
- **TLS replaces plain HTTP** on the one port the app has. There is no second port and no redirect. A server whose TLS
  settings are wrong does not start; it never falls back to plain HTTP. TLS 1.2 and 1.3 only. No
  `Strict-Transport-Security` header: a browser applies it to every port of the host name, which on a home server
  other programs share.
- **The files are checked like the machine key file** (schema design D18.5), before they are read. Either one that
  group or others can write to is refused. A key that group or others can read gives a warning, not a refusal,
  because Docker and Kubernetes mount secrets that way. The key must not be in the data folder or beside a book, where a
  backup would carry it.
- **A renewed certificate is taken up without a restart,** because a restart locks every encrypted book that has no
  machine key, and certificates are short-lived (a public one will last 47 days at most from March 2029). The app
  compares the files' contents at intervals rather than watching for changes, which mounts and swapped symbolic
  links can hide. It checks a new pair completely, and that the key belongs to the certificate, before using it. A bad
  pair, which may be a renewal half written, leaves the old one in use and logs a warning; so does a certificate close
  to its end. Open connections go on.
- **Logs say only what kind of problem it is:** a typed event with a reason and, for a certificate close to its end, the
  days left. Never a path, a name or date from the certificate, any part of a file, or a library's message. A
  certificate's names can hold a person's name.
- **The secrets rule and the `Origin` check take the scheme from the connection** when the client connects directly.
  Over TLS it is `https`, so secrets are allowed, the app's own origin is `https://`, and the session cookie is `Secure`.
  For a request through a trusted proxy, `X-Forwarded-Proto` still decides, because it speaks of the other link, from
  the browser to the proxy. A trusted proxy that connects over TLS but sends no `X-Forwarded-Proto` has not said that
  the browser's link is protected, so its requests may not carry secrets.
- **A trusted proxy may still connect over plain HTTP when the app's TLS is off,** and the app still cannot see whether that
  link is protected: list only a proxy on the same host. A proxy on another machine connects over the app's TLS.
- **Such a proxy should also check the app's certificate** (nginx does not unless told to, with
  `proxy_ssl_verify`): otherwise the link is encrypted, but to whoever answers. The docs say so.
- **Not included:** a certificate the app makes for itself, since browsers would warn about it and people would learn to
  click past the warning; and getting certificates (ACME), which a proxy or a certificate tool does better.

## Sign-in

Decided in issue #126 (confirmed 2026-12-22). Local accounts are built (issue #437), and so is OIDC (issue #438). It
adds to the network, `Host` and `Origin` rules above, which stay.

| Option | For | Against |
|---|---|---|
| **A. Local accounts first, then OIDC as an option** | Works in any household with nothing else installed; a user's password can also unwrap the book's key (schema design D18.5) | The app must store and check passwords |
| B. OIDC only | The app never holds a sign-in password | Every household must run, or sign up with, an identity provider |
| C. Trust the reverse proxy's sign-in (a user name in a header) | The least to build | Needs a proxy that authenticates; one mistake in its setup lets anyone be anyone |
| D. No sign-in, network rules only | Nothing to build | Anyone on the allowed network, and any program on a household device, can read and change every book |

**Decision: A.**

- **The app authenticates users itself, in server mode only.** Standalone keeps its per-launch token.
- **Local accounts** have a name and a password. Passwords are stored only as Argon2id hashes, in a server file
  separate from the book (schema design, open question 4), so a copied book or backup holds no credentials. A
  password follows the rule for secrets: TLS or loopback only (`SECRET_NEEDS_TLS`).
- **The first account needs a code from the server.** While there is no account, each start writes a new one-time code
  (20 characters, 100 bits) to `sign-in-code.txt`, an owner-only file in the data folder, and logs the warning
  `server.first_account_needed`, without the code. The first-account screen asks for it with a name and a password, so
  whoever reaches the server first cannot take it: only someone who can read the server's files can. Making the
  account deletes the file. The code is written only once the data folder's lock is held (Book files, below), so a
  second start by mistake does not replace the one the running server waits for. A setting that holds a password was rejected, as it would stay in the environment and in
  `docker inspect`; so was a code in the log, because logs are shared.
- **After that, people add each other.** Anyone signed in can add and remove accounts (*Settings → People*), after
  typing their own password again. There are no roles, so no administrator. The last account cannot be removed, nor one
  that is the last on some book's list (Several books, below).
  A removal names the account by a random id from the list, not by its name (issue #508), so one that was replaced
  while the confirmation was open stays: 409 `USER_GONE`. The ids are made at each start and are not in the accounts
  file, as a restart ends every session, and so every open confirmation.
- **Your own password** (issue #505) is changed in *Settings → People*, after typing the current one. That person's
  other sessions end and their sockets close; the session that made the change stays, under a new cookie; the old one works for ten
  seconds more, for requests the browser had already sent.
- **Names.** At most 64 characters, matched ignoring case. The lower-case name is the `app_user` subject. `local` is
  reserved: it is standalone's user, below.
- **The accounts file** is `sign-in.json` in the data folder: owner-only, written whole and swapped in. A damaged one
  stops the start; it is never taken for a server without accounts, which would offer the first account again. If
  every password is lost, the operator deletes the file and restarts: the next first account needs a new code.
- **Wrong passwords are throttled** as failed unlocks are, apart from them and counted by client and name, so signing
  in to one's own account does not clear the guesses at another's. The password typed again to add or remove an account,
  or to change one's own, is counted by user, outside the limit that all clients share, so a flood of wrong sign-ins cannot stop a removal.
  Whoever has the use of a person's open session can hold that person's own changes up this way, for at most five
  minutes at a time; someone else can still remove the account. One attempt is checked at a time. An unknown name takes
  as long as a wrong password and gets the same answer.
- **The `local` user** (schema design D17) stays as it is, for standalone. Nobody is it in server mode. A new user's
  settings start as a copy of its settings, so a household that already used the server keeps what it had chosen, and
  each person changes only their own from then on.
- **OIDC** is an option the operator configures (issue #438), beside local accounts; off unless it is. A user name in a
  proxy's header is never accepted as a sign-in, with or without it.
  - **The flow** is the authorization code flow with PKCE, for a client with a secret. `state`, `nonce` and the PKCE
    verifier are kept in the server's memory, found by a random token in a cookie, so only the browser that began a
    sign-in can finish it, once, within ten minutes. The ID token's signature, issuer, audience, expiry and nonce are
    checked with `nimbus-jose-jwt`, a maintained library, rather than by code of our own. Only signatures made with the
    provider's private key are accepted: not `HS256`, which the client secret makes, nor `none`. No token is kept.
  - **The callback and `SameSite`.** The browser comes back from the provider's site, so it sends no `SameSite=Strict`
    cookie then. The flow's own cookie is `Lax` for that reason, and is sent to the flow's own path only. The session's
    cookie stays `Strict`: the callback sets it and leads to `/`, whose files need no session, and the requests that
    page then makes are the app's own. The session the browser had when it began is ended, as at a sign-in with a
    password.
  - **Who may sign in** is a setting with no default, `oidc-allowed-users`: a list of `sub`s, or `*` for everyone the
    provider lets use this client. A provider such as Google serves everyone, so leaving it out stops the start rather
    than opening the books to all of them. Email addresses are not accepted in the list: a provider may let people
    change theirs, and only `sub` is promised to stay the same person's.
  - **Its users** are the provider's `sub`, with `OIDC:` before it in `app_user.subject`. Local accounts' subjects are
    in lower case, so a `sub` can never be taken for a local account or for `local`. The issuer is not part of it: there
    is one provider at a time, and moving it to another address keeps people's settings. They have no entry in the
    accounts file and no password here, so they cannot do what needs one's own password again (409
    `NO_SIGN_IN_PASSWORD`): add or remove accounts, or let a password unlock the book. They open a locked book with its
    own password, or the server does with the machine key.
  - **The session is the same** as a local account's, limits included. The app does not hear of a change at the
    provider: someone removed there or from the list stays signed in until their session ends, at the latest at a
    restart of the server.
  - **The client secret** is only ever in a file, `oidc-client-secret-file`, never in a flag or the environment. Unlike
    the machine key file, one that group or others can read is refused.
  - **TLS.** Signing in this way follows the rule for secrets too, as the session it makes is worth as much. The
    provider must be reached over `https`, or on the server's own loopback address.
  - **The provider is first asked at a sign-in**, not at start, so the server starts while it is down. The code for a
    first local account is still written, as a way in when the provider is not working, but the warning
    `server.first_account_needed` is not logged.
- **A session** is a random token in a cookie (`HttpOnly`, `SameSite`, and `Secure` over TLS), checked on every
  `/api/` request except those needed to sign in, else 401 `UNAUTHORIZED`. The server keeps the session, so signing out, an expiry or
  removing a user ends it at once. `SameSite` does not replace the Origin check: it ignores ports. So does the
  cookie itself: a browser sends it to every service on the same host name, whatever the port, so the app should have
  a host name of its own unless every other service on that name is trusted. A session ends 12
  hours after its last request, and 30 days after the sign-in at the latest. Sessions are held in memory only, so a
  restart signs everyone out. `GET /api/session`, which the web app asks to learn whether its session is still
  alive, and connecting the WebSocket never keep one alive, as a window
  left open does both by itself. What such a window fetches again after someone's change, a finished import or a
  dropped connection does count as use; the 30 days end it all the same.
- **A window acts only for the sign-in it shows** (issue #508). All tabs of a browser share the cookie, so one can
  sign in as someone else while another still shows the first person's form. Each answer names its sign-in in
  `X-MoneyRedux-Session`, by a random id that is not the token and signs nobody in. The web app sends back the first one
  it was given with every later request, and a request that names another than the cookie's is refused with 401
  `UNAUTHORIZED` before any route runs; the window then starts afresh as whoever is signed in now. An answer that
  arrives after that is dropped, so a save that was still reading does not go on to write. Signing out and
  *Lock now* are accepted from any window: they are for the whole browser and the whole book, and a refusal would
  leave open what someone meant to close. A request that names none, as a script's, goes by its cookie alone, and so
  does the WebSocket, whose upgrade cannot carry a header.
- **Open without a session:** `GET /api/sign-in` (whether this browser is signed in, whether the first account is still
  to be made, whether a password may be sent, and whether there is an OIDC provider), `POST /api/sign-in`,
  `POST /api/sign-in/first`, with a provider also `POST /api/sign-in/oidc` and `GET /api/sign-in/oidc/callback`, and the web
  app's files, which hold no data. `GET /api/health` is open too, for monitoring tools (issue #509): it gives only
  `status` and `mode`, the same to everyone. Everything else under `/api/`, `/api/session`, `/api/about` and the
  OpenAPI description included, needs one.
- **Signing in and unlocking the book stay separate** (schema design D18.5). A signed-in user may use the book;
  roles are not part of this decision. Someone who knows the book's password can let their own sign-in password unlock
  it too (issue #506): *Settings → People → Unlock the book when you sign in*. It is off until they turn it on, as
  it adds one more password that opens the book's file.
- **Never logged, nor in an error parameter:** account names, passwords, session tokens, a provider's `sub` (it can be
  an email address) and the OIDC client secret, nor a code, a token or an error text from the provider.
- **What `/api/ws` requires.** The upgrade passes the network, `Host` and `Origin` checks, and must also
  carry a valid session, else 401 `UNAUTHORIZED` before it opens. So a client that sends no `Origin` needs a session
  too. Nothing, the book's state included, is sent to a socket without one. A socket belongs to the session that
  opened it: the server closes it (code 4401) when that session ends, and its pings do not keep a session alive.

## Book files

Decided in issue #164.

- **Created owner-only.** A new book file is made `rw-------` (it is built under a temporary name that the final
  name is hard-linked to, so both are the same file), and a folder made for it is `rwx------`, from the moment each
  exists. SQLite gives the WAL and SHM sidecars the main file's permissions. Where there are no POSIX permissions
  (Windows) the inherited ACL of the data folder applies, and where permissions cannot be set at all (FAT, exFAT) the book is made with the folder's inherited permissions rather than failing.
- **One running app per book.** Before start cleans up after an interrupted write, the app takes an OS lock on
  `<book file name>.in-use` beside the book (for a book that is a link, beside the file it leads to as well), and
  holds it until the book is closed (issue #288); if an import will not stop, or the book does not close, it is
  held until the process ends. A second process
  on the same book logs `book.failed` with `IN_USE` and does not touch the first one's files: a server goes on
  without that book, and standalone exits if it is its only one. A lock file that cannot be opened or locked does the
  same (`LOCK_FAILED`). The empty file stays,
  and a process that dies holds no lock. If the book's folder does not exist yet, start makes nothing and takes
  no lock; setup or restore takes it when it makes the folder, and answers `BOOK_BUSY` if another app has it. This
  lock is per book; the data folder has its own.
- **One running app per data folder.** Both modes take an OS lock on `money-redux.lock` in the data folder at start,
  before the book is opened, and hold it until the book is closed (issue #192). A server that finds it taken, whatever
  book it was given, logs `server.data_dir_in_use` and exits: the first account's code, the accounts and an import's
  working files belong to the app already running. A `book-file` that is one of the app's own files there, such as the lock file, is
  refused before the lock is taken (`config.invalid`, `BOOK_FILE_RESERVED`), as the app would empty or replace the book.
- **A shared location is logged, not refused.** The book may be deliberately placed in a shared folder (#79), so
  startup is not stopped and an existing folder or file is never changed. If group or others can write to the
  book's folder (the real one, if the book is a symbolic link), or read the book file, the app logs the typed event `book.location_shared` (warn), without a path.

## Importer output files

Decided in issue #68. `raw.sqlite`, `staging.sqlite`, the private report and its directory hold names, payees, memos and
amounts. One class makes them all (`PrivateOutput`, on `OwnerOnly` in `common/`), by one rule:

- **Owner-only, or the run stops.** With POSIX permissions a file is `rw-------` and the directory `rwx------` from the
  moment it exists. Without them (Windows) each gets an ACL with a single entry, full control for its owner, which
  replaces the entries inherited from the folder; that is done while the file is still empty.
- **Read back before anything is written.** Some drives take a permission without an error and do not keep it (FAT or
  exFAT, some network shares). A plain file that is not owner-only once made is removed, and the run stops with
  `reason=OUTPUT_FILE_PERMISSIONS`; a private directory stops it with `reason=PRIVATE_DIR_PERMISSIONS`, before any work,
  copying the Money file included. Nothing is published, and an earlier `raw.sqlite` or `staging.sqlite` stays as it
  was. Refusing costs the user little: the output can go to another drive.
- **An existing private directory is checked, never changed**, on Windows by its ACL: no entry may allow anyone but the
  owner, and an ACL with no entries is refused, since a drive that keeps none reads that way. One made with Explorer also
  lists SYSTEM and Administrators, so it is refused: let the importer make it.
- **The server's imports are not read back.** Their files are encrypted with a key that exists only for that run (schema
  design D18.7), so nobody else can read them, and a server whose data folder is on such a drive can still import. An
  error while setting the access still stops them.
- **The book's own file keeps its rule** (Book files, above): the data folder's ACL applies on Windows, and a drive that
  keeps no permissions is not refused. A book is encrypted by default, stays where the user put it, and may be shared on
  purpose, and refusing it would leave the user without their book.

## Several books

Decided in issue #494 (2026-12-25). **Built so far**: the list (issue #611: `BookList`, `GET /api/books`), and several
books in it, with requests and windows that name theirs (issue #612: `Books`, `ServedBook`, `BookWindows`; in the web app
`src/api/whichBook.ts`), the people who may open each (issue #613: `BookList`, `SignIn`, `BookPeopleHandler`), and
making another and renaming one (issue #614: `Books`, `UnfinishedBook`, `BooksHandler`), and the screens to open, switch,
close and make one (issue #618: `BookMenu`, `BooksPage`, `WhichBook` in `web/src/book`), and deleting one or taking it off
the list (issue #615: `Books`, `BookFiles`), and the screens to rename, delete and take one off the list (issue #619:
`BookActions` in `web/src/book`), and opening or making a book anywhere on the PC in standalone (issue #617:
`FileChoices`, `ChosenBooksHandler`, `standalone/FileDialog`; `ChosenPlace` in `web/src/book`), and a machine key for
each book (issue #616: `MachineKey`, `MachineKeyFile`). In standalone one book is open at a time, as in Money. A server has several
open at once: each person picks their own, and each book lists who may open it.

| Option for a server | For | Against |
|---|---|---|
| A. One open book, switched for everyone | The least to change | One person's switch takes the book away from everyone else |
| **B. Several open books, each with a list of people** | Private and shared books on one server | Every request and socket must say which book it is for |
| C. One server for each book | Nothing to build | A container, a port, a host name and a set of accounts for each |

**Decision: B.**

**The list**

- **`books.json`, in the data folder, lists the books**: for each a random id the app makes, its name, where its file
  is, and on a server the people who may open it. It also holds the book each person used last, and the name and `sub`
  of the people who have signed in through OIDC, so that a book can be shared with them. It is owner-only and written
  as `sign-in.json` is (a new file, synced, then renamed over the old one). If it cannot be read, the app does not
  start: guessing could show a book to someone who may not open it. Anything in it that this version does not know counts
  as that too, as writing the file again would lose it.
- **Names are stored there unencrypted**, so that the list can show them while the books are locked. The screens where a
  name is typed say so. The book holds its name too, and corrects the list each time it is opened (after a restore, say).
  Names, ids and paths are never logged or put in an error.
- **A new book has a folder of its own**, `books/<id>/book.sqlite` in the data folder. Its key file, lock file and kept
  books are beside it, and two books never share a file name.
- **A server opens only books in its data folder**, plus the one its own `book-file` setting names. No client ever
  sends or receives a path.
- **In standalone a book can be anywhere on the PC.** The server runs there as the user, so it can show the system's own
  file dialog and keep the path to itself; a browser's dialog gives the page a copy, not the place. The app warns when it can
  tell that the folder is on a network drive or is synced by a cloud service, which can damage a book in use, and points
  to backups instead. A book can be taken off the list, which leaves its files alone. The list notes it if that is the
  book at the default place, which every start would else take in again; a start whose `book-file` setting names a book
  always lists it.
  - **The dialog is the app's own, the page only waits.** On Windows it is the system's (`IFileOpenDialog`, called through
    Java's foreign function interface, so the installer needs no further module), and it belongs to the app's Edge window:
    it is in front of it, and that takes no input meanwhile. On Linux and macOS it is Java's (`JFileChooser`), on top of
    the other windows. It may stay open for longer than a request, so `POST /api/file-choices` answers at once, and the
    page asks again until the user has chosen. A folder browser in the page was the alternative, had this not worked: it
    would show the user's folders to any request that has the token.
  - **The path stays in the server.** A page gets an id for the choice, and the folder, to show it; opening or making the
    book names the id. So a page can only have the app open what the user picked in the dialog. The list shows the folder of
    a book outside the data folder, never a file's name. A server has none of these routes.
  - **A file is looked at before anything is written.** It must be a book of this app, not in use by another app; one that
    is encrypted, or cannot be told from one, needs its key file beside it, unless the user says they have the recovery key.
    A file that the app may itself delete is refused (`PLACE_RESERVED`): its own files in the data folder, a `.replaced-`
    copy, which the next restore deletes, what an unfinished setup left, and anything in the installed app's folder.
  - **A new book gets a folder of its own**, `Money Redux`, in the folder chosen, as a book is several files and setup
    deletes what it did not finish. On Windows it has the permissions of the folder chosen; elsewhere it is the user's only.
  - **A missing book** is shown with the folder it was in. It can be looked for, and then keeps its id and its place in the
    list, or be taken off.
- **The first start with this feature** makes `books.json` with the existing book in it, where it is, and the folder
  `books/`. On a server
  everyone with an account may open it. OIDC sign-ins already in the book are added when it is first open, as the server
  cannot read them before. With no account yet, the first one gets it.
- **If `books.json` is missing but `books/` is there**, the list was lost, by a partial restore say. The start makes it
  again from the book `book-file` names and those under `books/`. An encrypted book has a placeholder for a name until it
  is opened; a plain one's is read from it. On a server nobody is on the lists it makes, since who was is not known, and a private book that is not
  encrypted has no other barrier. The start writes a one-time code to `books-code.txt`, as for the first account; someone
  signed in who types it is put on every book that has nobody, and shares each from there. The same code is written for a book
  that has nobody for another reason, such as one that a changed `book-file` adds. While there is no account and no OIDC, there is no code: the first account gets every book.

**Which book a request is for**

- **Every request for a book names it**, by id, in `X-MoneyRedux-Book`; `/api/ws` takes it in its query, as an upgrade
  cannot carry the header. A window keeps its book until the user picks another, so two tabs can show two books.
  A request that names none is accepted only while there is exactly one book it could mean, so that existing scripts go
  on working; otherwise it is refused with an error of its own (`BOOK_NOT_NAMED`). The server never guesses. A window
  that shows the list connects with `/api/ws?book=none`: it hears of no book, but it keeps a standalone server running.
- **A book the person may not open is answered exactly as one that does not exist**: 404.
- **Everything that goes with a book is per book**: its state, its lock, imports and their working files, the number of
  attempts at its password, pushed changes and what the browser stores. A socket gets news of its own book only.
- **Heavy work is not multiplied.** One import and one password derivation run at a time in the whole server, whatever the
  number of books. A second import is refused (`IMPORT_ELSEWHERE`); a second password waits its turn. Each open book has its own connections and page caches, so memory grows with the books that are open.

**Who may open a book (server)**

- **Anyone who can open a book can share it, or remove someone from it.** There is no owner and no role. It asks for
  one's own password again, as a change to an account does. Someone who signs in through OIDC has no password here, so
  they confirm without one: their session can already read and change the whole book, and a book they made could
  otherwise never be shared.
- **The list names a person** by the random id their account has in `sign-in.json` (which also names their wrap in a key
  file), or by `OIDC:` and their `sub`; not by name, so an account made again with the same name is on no list. Someone on a list whose account
  is gone, as the accounts file was deleted or replaced by an older copy, counts as nobody, and so does
  someone from OIDC whom the settings no longer let in. An account cannot be removed while an import it started makes a book (`BOOK_BUSY`).
- **The list is checked again where it matters**, not only when a request arrives: under the book's lock before its data
  is read, copied or replaced, and before each message to its windows. A book made or restored while another person's
  request was on its way is so never shown to them. A change of a password or a key that was let in just before its
  sender was taken off the list still finishes; it needs the book's password anyway. While an import makes a book, only whoever
  started it can see it. Taking someone off is refused if it cannot be written, as a restart would undo it.
- **Whoever makes a book is the only one on its list.** A new account can open nothing until someone shares a book with
  it; the form that adds the account offers to share the book in use.
- **A book is never left with nobody.** The last person cannot be removed from it, nor can an account be removed that is
  the last on some book: share or delete the book first. Removing an account takes it off every list.
- **Removing someone** closes their windows on that book at once and removes the wrap that lets their sign-in password unlock it.
  If they know the book's own password and have a copy of its files, only replacing the recovery key
  and the password protects what is entered later.
- **Being on the list does not unlock an encrypted book.** It still needs its password, a sign-in password that unlocks it
  (schema design D18.5) or a machine key. Once unlocked, it is open to everyone on its list and nobody else. For a book
  that is not encrypted the list is the only barrier, and it does not guard the files.
- **The first account made with the server's code can open every book**, so that a server whose `sign-in.json` was
  deleted (forgotten passwords) does not lose its books. Encrypted ones still need their password.

**Opening, closing and starting**

- **Closing in standalone** closes the book in every window and shows the list. It is refused while an import or a re-key
  runs (`BOOK_BUSY`). Opening another book closes the first in the same way, once the other is open: if that fails
  (`BOOK_OPEN_FAILED`), the first stays as it is. A request for a book that is not open answers 423 `BOOK_CLOSED`.
- **Closing on a server** only takes that person back to the list. The book stays open for the others, and for the
  server's own work, until *Lock now* or a stop. *Lock now* still locks it for everyone. The server notes the close, so
  that this person's next window or sign-in shows the list, also when there is only one book.
- **An entry not saved** is warned about first, in the window where the book is closed or switched. A form on a page
  says that it holds one with `useUnsaved` (`web/src/app/unsaved.ts`).
- **The app opens the book used last**, per person on a server. After a book was closed on purpose, the next start, or
  sign-in, shows the list. With no book at all, setup is shown, as now. In standalone a `book-file` setting comes first:
  whoever sets it asked for that book.
- **A server opens every plain book at start, and every encrypted one that has a machine key.** The rest start locked.
  A book that cannot be opened no longer stops the server: the list shows it with its problem, and the others work.
- **Signing in unlocks one locked book at most**, the one the person used last, if their sign-in password opens it
  (D18.5). Trying them all would make a sign-in slower with every book. For the others the password is asked for when
  the book is opened.
- **`book-key-file` may hold several machine keys**, one on each line, tried against each book in turn; a file with
  one key works as before. A machine key belongs to one book, so one book can open at start while another waits.
  The file may not be in the folder of any book in the list, whether or not the server opens that book.

**Making, renaming and deleting**

- **A new book** has the choices of the first setup: blank, from a Money file, or from a backup. It never replaces a
  file that exists. On a server anyone signed in can make one.
  - `POST /api/books` gives an id with no book behind it yet, and the first setup's own routes then make the book under
    that id. In standalone this closes the open book, as only one is open at a time.
  - It is in the list once it is finished: it has its name and base currency. Until then only whoever began it can use
    it, and each person has at most one: beginning another gives up the last, as does *cancel*, a stop of the app, or
    the removal of their account.
  - Its folder holds a file, `setup-unfinished`, from before the first other file until the book is finished. After a
    crash the next start deletes what a setup makes beside that file, unless another app has the book open. An encrypted
    book could not be looked into to tell whether it was finished. A folder without the file is never touched, and a
    list made again takes in no book beside it.
  - The file is renamed `setup-finished` just before the write that finishes the book, which fails if that cannot be
    done, so a finished book is never taken for an unfinished one. A crash between the two leaves no book, except that an
    encrypted one, which cannot be looked into, is kept and listed; opened, it asks for its name.
  - A start looks for these files in `books/` only. A book being made in a folder the user chose is therefore noted in
    `books.json` (`making`) before its folder is made, and until the book is listed or given up. Nothing is made if the
    note may not outlast a power cut.
  - **Whatever is at that place later may be something else,** such as another drive's. The file in the folder therefore
    holds the note's id, and without it nothing there is deleted or listed. A book that can be seen to have its name is
    never deleted, whatever the file says.
  - A start that finds no folder there drops the note only if the folder the user chose is still the same one, told by
    its inode, or on Windows by the drive's serial number. Otherwise the drive may only not be there now, and the note
    stays for a later start. That of a drive that never comes back stays for good: this version does nothing with it, and
    only an older one minds.
  - That file is deleted once the list with the book is on disk. If the list cannot be written, the next start adds the
    book. On a server nobody is on its list then: whoever has the code from the data folder opens it, as after a lost
    list.
- **Renaming** is for anyone who can open the book, while it is open. The name changes in the book first, then in the
  list.
- **Deleting** asks for the book's name, typed, and for the book's password if it is encrypted (or, on a server, a
  sign-in password that unlocks it). It is refused while an import or a re-key runs, and on a server while the book is
  still shared with anyone else, so that nobody loses a book through someone else's click.
  - It removes the book, its logs, its key file, unfinished copies, and the replaced copy a restore kept. Backups stay.
    Books set aside by a restore stay as well, as the app never deletes those (schema design D13); the screen says how
    many there are. So does a key file that was set aside because it is not the book's (`.keys.unused`).
  - Only regular files with the names the app itself gives them are removed, and never those of another listed book in the
    same folder. The lock file stays, as it does when the app stops, unless the book had a folder for itself: another app
    can have taken the lock by then. A book whose own file is a link is refused, as the book would stay behind it. So is one that is gone
    from a place outside the data folder: its drive may only not be there now.
  - Any book can be deleted, whether or not it opens: locked, damaged, or made by a newer version. The password has to
    open the key file, not the book. One that is damaged or gone and has no key file that can be read asks for none. An encrypted book whose
    key file is lost has nothing to check a password with: it is unlocked with its recovery key and given a new
    password first.
  - Someone on the list who can no longer sign in does not count as sharing it. On a server that has just begun to keep lists,
    with OIDC on, a locked book must be unlocked first: who has used it through OIDC is still to be read from it.
  - The list first marks the book as being deleted: its entry moves from `books` to `deleting`, in one write, so from then
    on it is in no list, for any window or start. If the app stops halfway, or a file cannot be deleted, the next start
    finishes the job, before it looks for books. Until then no other book is made at that place, and the start stops if
    it cannot write that it is done: a later one would else delete a book put there since.
  - The files are removed, not overwritten, so a plain book's contents may be recoverable from the disk. The screen says so.

## Data folder

Decided in issue #77; the standalone rule is from issue #64.

- **The default folder's name** (issue #269) follows each platform's convention: `MoneyRedux` on Windows and macOS,
  lowercase `money-redux` on Linux. Early builds used `money-redux` on Windows and macOS too. That folder is not
  read, migrated or deleted: the app starts with a new, empty data folder, and whatever the old one holds stays there
  until its owner moves or deletes it. That includes the working files of an interrupted import, which only a start
  with `--data-dir` pointing at the old folder clears, and an early build still running there, which a new launch does
  not find. `server/README.md` (Data folder) gives the steps.
- **Both modes refuse a data folder that group or others can write to.** Whoever can write to it can replace the
  book, its WAL or the lock file, and the app trusts what it opens. In server mode the folder holds the whole
  household's books and the accounts, and the sign-in does not guard files, so the folder's permissions are their only
  local protection: the same rule as standalone, by the same code (`DataFolder.prepare`).
- **What is checked.** Before anything is written (the log folder defaults to inside the data folder), a missing
  folder is created owner-only (`rwx------`), and the per-user default, which is the app's own, is restricted again
  on every start. A folder that is configured (`data-dir`), or a default path that is a symbolic link, is never
  changed: if group or others can write to it, startup stops with `config.invalid` (`DATA_DIR_NOT_PRIVATE`,
  `data-dir`), never the path. Only the permission bits are read, as the process sees them. Where the file system
  has no POSIX permissions (Windows), an existing configured folder, or a default path that is a symbolic link, is
  neither checked nor changed (issue #76).
- **The container.** The image creates `/data` owned by its own user (uid 10001) with mode `700`, and sets
  `data-dir` to it. A named volume starts as a copy of that folder, so it passes with no setting. A bind mount
  keeps the host folder's mode: one made with `mkdir` under the usual umask (`755`) passes; a group- or
  world-writable share (some NAS defaults are `775` or `777`) is refused, and the operator makes it owner-only
  (`chmod 700`) or opts out. The check is about writing: in a folder that only passes (`755`), other local users
  can still read the book, so the docs recommend `700`. A root-owned or uid-mapped volume (rootless Docker or
  Podman) is checked on the bits the container sees; if the container's user cannot write there, startup stops
  when the log folder is made (`server.start_failed`), or, with the log folder elsewhere, when the book is made
  (`book.failed`), as before. The app never changes the volume's permissions: the operator manages it, and other
  containers or backup jobs may rely on them.
- **A server run from the jar.** The same as standalone: with no `data-dir`, the per-user folder is created and
  kept owner-only; a configured folder is checked and never changed.
- **Crash files** go to an owner-only `crash/` folder in the data folder, made at start in both modes, never to the
  log folder (schema design D18.7). The container image points the JVM at it and keeps core dumps off.
- **Opt-out, server mode only: `allow-shared-data-dir=true`.** For a volume whose group write access the operator
  means, such as one a container platform makes group-writable for the app's own group (Kubernetes `fsGroup`). It
  skips only the group-and-others write check: a missing folder is still created owner-only, the default folder is
  still restricted, and a file, or a missing folder named through `..`, is still refused. It is taken only from the
  flag or the environment variable, never from `money-redux.properties`: that file can sit in the folder it would
  open up (in the container the working folder is the data folder), so whoever can write there could grant it.
  While it is set, the server logs the warning `server.data_dir_shared` at every start, before the book is opened.
  Standalone has no opt-out: on a desktop, the other local users are exactly whom the check keeps out, and there is
  no managed volume.

## Money scale

Decided in issue 210. Every `_cents` amount, in the database and the API, is an integer in the currency's minor
units as the book's `currency` table holds them: ISO 4217's, seeded from `server/src/main/resources/seed/currency.csv`.
The server publishes them at `GET /api/currencies` (code, `minorUnits`, historic, enabled), every currency in the
book. The web reads the list once and passes a currency's minor units to every money helper (`formatMoney`,
`parseAmount`, `formatAmountInput`); `Intl` supplies only the symbol, separators and order. A currency the book does
not have is an error, never a guessed scale.

- **Why not `Intl`'s digits.** They are CLDR's customary display precision, not the accounting minor unit: 23 of
  the seed's 193 currencies differ, such as AFN, HUF, IDR, COP and PKR (ISO 2, `Intl` 0), IQD (ISO 3, `Intl` 0) and
  BEF, GRD and PTE (ISO 0, `Intl` 2). They can also change between browsers and ICU versions, so two browsers in
  one household could scale the same typed amount differently.
- **Why not align the seed with `Intl`.** The Money importer takes amounts in hundredths and refuses a base
  currency whose minor units are not 2, so a book in HUF, IDR or COP could no longer import; existing books would
  need a rescale that loses fractions Money stored.
- **Display.** Amounts show all their minor units (`Rp 15.000,00`), which keeps register columns aligned and
  never hides a stored fraction. Hiding trailing zeros where `Intl` shows fewer digits could be a later setting.
- **The seed** is checked against the JDK's copy of the ISO 4217 table, historic codes included
  (`SeedTest.currencyMinorUnitsMatchIso4217`); any difference is listed there with its reason.

## Large numbers

Decided in issue 208. The book stores 64-bit integers, but a browser's `JSON.parse` reads every JSON number as a
double, which holds whole numbers exactly only up to 2^53 - 1 (9,007,199,254,740,991).

- **Quantities (x 10^8) and prices (x 10^10) are strings** of decimal digits, such as `"9007199254740993"`, in answers
  and in request bodies: the fields that end in `E8` and `E10`, and any finer scale added later. They reach the limit at
  90,071,992.54 units and at a price of 900,719.92 per unit, which real holdings can pass. Any 64-bit value is taken, in
  the one form the server writes (no sign for a positive number, no leading zero, decimal mark or exponent); a JSON
  number is refused. The web does arithmetic on them as `BigInt` and formats them from their digits.
- **Every other integer is a JSON number**: amounts (`Cents`), rates and ratios (`E6`), versions and counts. The server
  refuses one past 2^53 - 1, either sign, in a request body (`BAD_REQUEST` with the field), and so does the web when it
  is typed. For money that is 90,071,992,547,409.91 in a currency with cents.
- **An amount past the limit can still be in an answer**, from an import or worked out from others, such as a holding's
  value or a statement's difference. The server sends its exact digits. The web marks that one figure as not read
  exactly (`web/src/api/client.ts`): it is shown as more than the limit (`>$90,071,992,547,409.91`), or less for a
  negative one, and so is a sum with it, or as unknown when the sum has amounts of the other sign, which may bring it
  below the limit. Nothing else in the answer is affected, so the price, account or statement behind the figure can
  still be put right. The web sends no such figure back (`FIGURE_TOO_LARGE`), and the server
  enters no valuation or statement adjustment past the limit.
- **Why not strings for everything.** Amounts are read and compared on nearly every screen, and no household amount
  comes near the limit. **Why not a limit for everything.** A high-priced share, or many units of a cheap one, could then
  be neither entered nor shown.

## v1 scope

Import from Money (all history) and re-import that applies only changes; accounts, transactions, splits, transfers, payees, three-level categories,
classifications, reconciliation (after v0.1); scheduled bills and a cash-flow forecast; investments (holdings, gains, market
value, manual prices, value-only accounts); loans (rate, term, principal and interest split); multiple currencies
with a base currency; a simple monthly budget; adjustable reports including an annual tax report; backup and
export.

After v1: downloaded transactions from financial institutions, automatic price and exchange-rate updates, receipt
capture on the phone, other importers (QIF, OFX, other apps).
