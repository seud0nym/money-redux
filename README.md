<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/brand/logo-dark.svg">
    <img src="docs/brand/logo-light.svg" alt="Money Redux" width="360">
  </picture>
</p>

[![Latest release](https://img.shields.io/github/v/release/seud0nym/money-redux?label=release)](https://github.com/seud0nym/money-redux/releases/latest)
[![CI](https://img.shields.io/github/actions/workflow/status/seud0nym/money-redux/ci.yml?branch=main&label=CI)](https://github.com/seud0nym/money-redux/actions/workflows/ci.yml?query=branch%3Amain)
[![Tests](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fseud0nym%2Fmoney-redux%2Fbadges%2Ftests.json)](https://github.com/seud0nym/money-redux/actions/workflows/coverage.yml)
[![Test coverage](https://img.shields.io/endpoint?url=https%3A%2F%2Fraw.githubusercontent.com%2Fseud0nym%2Fmoney-redux%2Fbadges%2Fcoverage.json)](https://github.com/seud0nym/money-redux/actions/workflows/coverage.yml)
![Java version](https://img.shields.io/badge/dynamic/xml?url=https%3A%2F%2Fraw.githubusercontent.com%2Fseud0nym%2Fmoney-redux%2Fmain%2Fpom.xml&query=%2F%2F*%5Blocal-name()%3D%27maven.compiler.release%27%5D&label=Java)
[![Licence](https://img.shields.io/github/license/seud0nym/money-redux?label=licence)](LICENSE)
![Last commit](https://img.shields.io/github/last-commit/seud0nym/money-redux/main)

An open-source personal finance app for people who outgrew, or lost, Microsoft Money.

Money was discontinued years ago, but plenty of people still keep their books in it. Money Redux aims to replace it
without losing any history: import your `.mny` file, then carry on recording, reconciling and forecasting, on your
PC or from your phone.

**Status: early development.** It can already hold and run your books, but it is young: keep your Money file, and make
backups. This page describes the latest code on `main`; the newest
[release](https://github.com/seud0nym/money-redux/releases) can lack some of it.

## What works now

- **Import from Microsoft Money:** accounts, transactions, splits, transfers, categories, payees, investments, loans,
  scheduled bills and budgets. Import a newer copy of the file later, and the book follows it.
- **Accounts and transactions:** a register with keyboard entry, a filter and a menu on each transaction; add, edit
  and close accounts; tidy payees and categories.
- **Bills and deposits,** entered by you or automatically when due, also from an account's entry form, or made from a
  transaction you already have, and a cash-flow forecast over several accounts.
- **Balance** an account against a bank or card statement, and enter the card's payment when it is done.
- **Investments:** holdings, gains and market value, with prices you type in, and for each account its investment
  transactions beside its cash, entered and changed there: purchases, sales, dividends and the like.
- **A Home page** with favourite accounts, coming bills, the forecast, spending and investments.
- **Several books,** each with its own password: open one, switch to another, start a new one, or rename or
  delete one. On a PC, a book can be anywhere, such as on a USB drive. On a server, each person sees only the books they
  may open, and can share them with others.
- **An encrypted book,** opened with a password or a recovery key, and encrypted backups you make and restore in the
  app. An encrypted export holds the whole book as JSON, so your records do not depend on the app.
- **On one PC, or on a home server** (an early preview, see below) that the household signs in to from a browser.

## Still to come (v1)

- A screen for a simple monthly budget. Budgets are imported from Money, but not shown yet.
- Adjustable reports.
- Several currencies. For now the import treats every account as being in the book's base currency, so a Money file with
  accounts in other currencies does not come over correctly. The totals of accounts you add in another currency are
  not converted.

The [milestones](https://github.com/seud0nym/money-redux/milestones) show what is planned next.

## Importing your Money file

1. In Money, make a copy of your file (a backup is a different format: copy the `.mny` file itself), and close Money.
2. Start Money Redux. When it asks you to set up your book, choose *Import from Microsoft Money*. Do this before you
   set up an empty book: a Money file cannot be imported into a book that already has its own categories. If you
   have a book already, make another one from the Money file in the list of books.
3. Choose the file, type its password if it has one, and choose how to protect the new book. The page also explains an
   optional step, done in Money first, that lets the import recover your account numbers. The book keeps the last four
   digits, or the full numbers if you turn that on under *Settings* and import the file again.
4. Save the recovery key you are shown. It is the only other way into the book if you forget the password.

The Money file is only read, never changed. You can go on using Money and import the file again under *Import*: the
Money file then wins, so changes made here to what came from Money are undone. The app asks before it removes entries
you made here.

## How it is built

Java 25 (Javalin, jOOQ, Flyway) with SQLite, and a React + TypeScript web UI. The Money importer reads `.mny` files
with [Jackcess](https://jackcess.sourceforge.io/). See [`docs/architecture.md`](docs/architecture.md).

The coverage badge is the share of hand-written Java and TypeScript lines that the automated tests run,
measured after each change to the code on `main`. The `coverage` profile in [`pom.xml`](pom.xml) says how to measure the Java part yourself.

**Privacy by design:** logs and errors never contain payees, memos, amounts or file names, so problems can be
diagnosed, including with AI coding assistants, without exposing anyone's finances. See
[`docs/privacy-and-logging.md`](docs/privacy-and-logging.md).

## Building

You need JDK 25, Maven 3.9 or later, and Node (the version in [`web/.nvmrc`](web/.nvmrc)) for the web UI.

```
mvn -B verify
```

## Running the jar

`mvn -B verify` also produces one runnable jar with the web UI inside: `server/target/money-redux.jar`. Tagged
releases attach it as `money-redux-<tag>.jar` on the GitHub releases page. It needs only Java 25, on any OS. From
the repository root after a build:

```
java -Xms128m -jar server/target/money-redux.jar
```

For a downloaded release, use its file name instead (`java -Xms128m -jar money-redux-<tag>.jar`).

**Crash files.** Java's crash files (`hs_err_pid*`, `replay_pid*`) hold some of the program's memory, and a core
dump holds all of it, your book's key included. They are not safe to share, unlike the logs. To keep them out of the
way, turn core dumps off and have crash files written to the `crash` folder in the data folder, which the app makes
owner-only:

```
ulimit -c 0
java -Xms128m -XX:-CreateCoredumpOnCrash "-XX:ErrorFile=<data-folder>/crash/hs_err_pid%p.log" "-XX:ReplayDataFile=<data-folder>/crash/replay_pid%p.log" -jar server/target/money-redux.jar
```

Keep the quotes: the data folder's path can hold spaces. The app makes the folder when it starts; before that, a
crash file goes to the current folder. **Never paste or attach anything from `crash/` to an issue.** Never turn on a
heap dump option (such as `HeapDumpOnOutOfMemoryError`) on a real book: a heap dump holds the key and your data.

**Memory.** The server needs a Java heap of at least 128 MiB, or an encrypted book cannot be unlocked. `-Xms128m`
makes sure of it on a small machine without limiting the heap on a larger one; if you set `-Xmx` yourself, make it
128 MiB or more. Allow the machine at least 512 MiB of memory. Importing a large Money file needs more: a
heap of 384 MiB was enough for one with about 300,000 transactions. See
[Running in a container](#running-in-a-container).

Double-clicking the jar does the same on a desktop where `.jar` files open with Java. Standalone mode starts the
server on a free loopback port and opens the app in its own window; closing the window stops the server. For a
household server, add `--mode=server` (settings: [`server/README.md`](server/README.md)).

The Money importer can also be run on its own, without the app: see [`importer/mny/README.md`](importer/mny/README.md).

## Installing on Windows

Tagged releases attach an installer, `money-redux-<tag>.msi`, to the GitHub releases page. It brings its own Java, so
the only other thing needed is Microsoft Edge, which Windows includes, for the app's window. It installs for the current user only, to
`%LOCALAPPDATA%\MoneyReduxApp`, with no administrator rights, and adds Start menu and desktop shortcuts.

**Warnings.** The installer is not signed yet, so Windows SmartScreen warns about it. Go on only with a file downloaded
from this repository's releases page.

- **Downloading it with Edge:** Edge says the file isn't commonly downloaded. Point at it in the downloads list, choose
  *…* and *Keep*. Edge then asks again, with only *Delete* and *Cancel* in view: open the arrow beside *Delete* and
  choose *Keep anyway*.
- **Running it:** if Windows shows a blue warning, choose *More info*, then *Run anyway*.

**Memory.** Allow the machine at least 512 MiB of memory for the installed app. It starts Java with `-Xms128m`, the
heap needed to unlock an encrypted book, and lets it grow with the memory available.

**Taskbar.** Pin the app from its Start menu entry, or while its window is open. The window shows under the pinned icon,
and clicking the icon, or a shortcut, brings the open window forward. To open a second window on purpose, make a
shortcut that starts `Money Redux.exe` with `--new-window=true`. An icon pinned with v0.2.0 or earlier keeps showing the
window beside it: unpin it and pin the app again.

Uninstalling the app keeps your books: they are in the data folder, `%LOCALAPPDATA%\MoneyRedux`
([Data folder](server/README.md#data-folder)), or in the folders you chose for them. **Crash files** go to the `crash` folder there, and no memory dump is
written. **Never paste or attach anything from `crash/` to an issue.**

To build the installer yourself, on Windows with JDK 25 and the [WiX Toolset](https://wixtoolset.org/), after
`mvn -B verify`:

```
powershell -ExecutionPolicy Bypass -File packaging\windows\build-installer.ps1
```

The installer is written to `server/target/installer`. Every CI run also keeps one, as the artifact `installer` on the
run's page (sign in to GitHub to download it), for trying a change before it is released. It installs over a release,
and a later release installs over it. Back up your book first, and run only builds you trust: it opens the same book,
and can change it so that an older version no longer opens it.

## Running in a container

**Server mode is an early preview.** The sign-in is new: everyone who signs in can add and remove other people, and
reaching the server from another device needs HTTPS (below). For books you depend on, use the app on your PC for now, or
keep good backups.

A container image for server mode is published to the GitHub Container Registry on every push to `main`
(`ghcr.io/seud0nym/money-redux:main`) and on every release (`:1.2.3`, `:1.2` and `:latest`). It runs as a
non-root user, listens on port 8080 and keeps all its files in the `/data` volume. Back up that volume to back up
your books.

```
docker run -d --name money-redux -p 127.0.0.1:8080:8080 -e MONEYREDUX_ALLOW_PLAIN_SECRETS=true -v money-redux-data:/data ghcr.io/seud0nym/money-redux:latest
```

Or with Compose (`compose.yaml`):

```
services:
  money-redux:
    image: ghcr.io/seud0nym/money-redux:latest
    ports:
      - "127.0.0.1:8080:8080"
    environment:
      MONEYREDUX_ALLOW_PLAIN_SECRETS: "true" # only while published on loopback: see below
    volumes:
      - money-redux-data:/data
    restart: unless-stopped

volumes:
  money-redux-data:
```

**Crash files.** If Java crashes in the container, the crash file goes to `/data/crash`, which only the app's user
can read, and core dumps are off. A crash file holds some of the app's memory: **never paste or attach anything from
`crash/` to an issue**, and never turn on a heap dump option (through `JAVA_TOOL_OPTIONS`, say) on a real book.

**Memory.** Give the container at least 512 MiB to create and use a new book. Creating and unlocking a new encrypted
book takes about 300 MiB, and a 256 MiB limit gets the container killed. The image starts Java with `-Xms128m`, the
heap needed to unlock an encrypted book. If you set `JAVA_TOOL_OPTIONS`, any `-Xmx` must be 128 MiB or more.

**Importing a Money file needs more.** Importing it again needs about the same as the first time. These limits were
enough for both with a synthetic file and an encrypted book, with Java's default heap, a quarter of the container's
limit:

| Transactions | Money file | Memory limit |
|---|---|---|
| about 100,000 | 150 MB | `--memory 768m` |
| about 300,000 | 440 MB | `--memory 1536m` |

A first import of the smaller file failed with 512 MiB, and of the larger one with 1 GiB. With too little memory an
import fails and the app says it ran out of memory, or it runs for many minutes without finishing; give the container
more and try again. In Compose, set `mem_limit`.

These publish the port on the host's loopback address only, so only that machine is meant to reach it. Docker Engine before 28.0.0 let other hosts on the same local network reach
loopback-published ports; use 28.0.0 or later, and still keep untrusted hosts off the network.

`MONEYREDUX_ALLOW_PLAIN_SECRETS=true` lets passwords and keys, the book's recovery key included, travel over plain
HTTP, which is safe there because they never leave the machine; without it the app refuses, since inside a container
it cannot tell that you are on the same machine.

To serve your household, put a reverse proxy that adds TLS on the same host, list its address, as the container sees
it, in `MONEYREDUX_TRUSTED_PROXIES`, and remove `MONEYREDUX_ALLOW_PLAIN_SECRETS`: nobody can sign in over plain HTTP
from another machine, because the password would cross the network in clear. Keeping the setting and publishing on a
LAN address (`-p <lan-address>:8080:8080`) also works, and lets anyone who can watch your network read the passwords
and the recovery key. Publishing on all host addresses (`-p 8080:8080`, or `"8080:8080"`) is an explicit opt-in: do it
only on a host no untrusted network can reach.

The app does not log search text, but a reverse proxy's access log normally records the full request address. Search
queries put payee names and memo words in `?q=`, so the access log can hold them. To leave the query string out in
nginx, use `$uri` instead of `$request_uri` in the log format:

```
log_format moneyredux '$remote_addr - $remote_user [$time_local] '
                      '"$request_method $uri $server_protocol" $status $body_bytes_sent';
access_log /var/log/nginx/access.log moneyredux;
```

Then open `http://127.0.0.1:8080`, or your proxy's `https://` address.

**The first account.** The app asks for a code that proves you run the server. Read it with:

```
docker exec money-redux cat /data/sign-in-code.txt
```

Type it with a name and a password. Add the rest of the household in *Settings → People*, where each person can
also change their own password. A person you add can open no book until someone who can open it shares it with
them, also in *Settings → People*: [Who may open a book](server/README.md#who-may-open-a-book). If you upgrade from a
version without a sign-in, your books are kept, and the first start asks for this first account too. If you upgrade
from one with a sign-in, everyone who has an account can still open your book. More, including forgotten passwords and
monitoring: [Sign-in](server/README.md#sign-in).

**Single sign-on.** If the household already signs in through an OpenID Connect provider, such as Authelia, Authentik or
Keycloak, the app can use it too, beside its own accounts. It is off unless you set it up:
[Single sign-on](server/README.md#single-sign-on-oidc).

**Moving a book from your PC to a server.** The server must run the same version as the PC, or a newer one.

1. In the app on the PC, choose *Settings → Backup* and make a backup. Then close the app.
2. Start the server with an empty data volume, open it in a browser and make the first account.
3. On the *Set up your book* screen, choose *Restore from a backup*. Give the file, the backup password, and the book's
   own password if it has one. The book keeps that password and its recovery key.

From then on, use one of the two: the PC's book stays where it was, and the copies do not follow each other. To move
back, do the same the other way round; on the PC, restore under *Settings → Backup*, over the book that is there.

**What is exposed.** Each book lists the people who may open it. Each of them can read and change all of it, share it
with others and take people off it; there are no roles. To anyone else who signs in, the book does not exist. The list
does not guard the files: whoever runs the server can read a book that is not encrypted, and can give themselves the
first account. The sign-in is one layer, not a reason to put the app on the internet. It listens on
every address of the container (`0.0.0.0:8080`) and serves only clients on private and local networks (loopback,
10/8, 172.16/12, 192.168/16, link-local, IPv6 unique-local), refusing everyone else with 403. That default checks
the kind of address, not whose it is: a guest, IoT or neighbouring private network that can reach the server is
served too. Set `MONEYREDUX_ALLOWED_NETWORKS` to your household's own ranges, or make sure only the household
network can reach the port. Publish the port on a trusted LAN only, never to the internet (no port forward, no
internet-facing proxy); use a VPN for remote access. Every reverse proxy in front (one that adds TLS, say) must be
listed in `MONEYREDUX_TRUSTED_PROXIES` (its own address only), or every request through it is refused, and must
append the address it saw to `X-Forwarded-For`: a proxy that relays the client's own header unchanged lets clients
pick their address. A request that changes data, or opens the live connection, from a page on another site is
refused too, so a web page open in a household member's browser cannot write to your books; a proxy that
rewrites `Host` (nginx's default) must then send `X-Forwarded-Host` or pass `Host` through, and one that adds TLS
must send `X-Forwarded-Proto`, or the app's own changes are refused. A NAT or proxy that hides the client's address defeats the check. Details:
[Server mode access](docs/architecture.md#server-mode-access) and [`server/README.md`](server/README.md). The image sets `MONEYREDUX_MODE=server` and the other settings in
[`server/README.md`](server/README.md) can be passed as `MONEYREDUX_*` environment variables. The data volume must
be on local disk, not a network share. To use a host folder instead of a named volume, make it owned by user and
group 10001 and not writable by others (`chown 10001:10001 <folder> && chmod 700 <folder>`), then mount it at
`/data`.

To build the image yourself, build the jar first (`mvn -B verify`), then `docker build -t money-redux .` from the
repository root.

## Disclaimers

### Use of AI

Most of this app is written with AI coding assistants, mainly Claude Code, under the direction of the maintainer, who
decides what is built and what is merged. They write code, tests and documentation, and investigate issues.

- Each change is a pull request that has to pass the automated tests, and AI reviewers comment on it too.
- The rules the assistants work under are in the repository: [`CLAUDE.md`](CLAUDE.md) and [`AGENTS.md`](AGENTS.md).
  They forbid reading real financial data: tests and examples use made-up data.
- The app itself contains no AI, and sends none of your data to an AI service.

Contributors may use AI tools too, if they check the result and include tests.

### Your records

This is young software, provided without warranty (see the [licence](LICENSE)), and it is not financial or tax advice.
Check its figures against your bank's before you rely on them, keep your Money file, and make backups.

## Licence

[MIT](LICENSE)

Microsoft Money is a trademark of Microsoft Corporation. This project is not affiliated with or endorsed by
Microsoft.
