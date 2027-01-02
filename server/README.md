# server

The app server: Java 25, Javalin, jOOQ, Flyway, SQLite. Serves the JSON API, its OpenAPI description, the WebSocket
used for change notifications and standalone shutdown, and the built web UI.

It holds everything the app does today: the encrypted book file, its backups, the Money import, accounts and
transactions, bills and the forecast, investments, and the sign-in of server mode. The OpenAPI description, at
`/api/openapi.json`, lists every route. The sections below cover running it and the parts with rules of their own.

`GET /api/about` reports the packaged version, full and short commit ids, commit and build times, the build's dirty
flag, operating mode, current book schema version (null when no book is open), SQLite version and Java runtime
version. It contains no file paths or machine or user names. Run `java -jar server/target/money-redux.jar --version`
to print the version, short commit and commit date and exit without starting the server or opening a book. Source
archives without Git metadata report the commit fields as `unknown`.

## Run

The entry point is `io.github.seud0nym.moneyredux.server.Main`. From the repository root, `mvn verify -pl server -am` builds `server/target/money-redux.jar`, a shaded jar holding the
server, its dependencies and the web UI: `java -Xms128m -jar server/target/money-redux.jar` (the server needs a heap
of at least 128 MiB: see [Running the jar](../README.md#running-the-jar)). CI smoke-tests it (`.github/scripts/smoke-jar.sh`), and a `v*` tag attaches it to
a GitHub release (`.github/workflows/release.yml`).

## Configuration

Order: flags (`--key=value`), then `MONEYREDUX_*` environment variables, then `money-redux.properties`, then defaults.

| Setting | Flag | Variable | Property | Default |
|---|---|---|---|---|
| Mode | `--mode` | `MONEYREDUX_MODE` | `mode` | `standalone` (or `server`) |
| Host | `--host` | `MONEYREDUX_HOST` | `host` | `127.0.0.1` standalone (loopback only: `localhost` and `::1` also accepted), `0.0.0.0` server |
| Port | `--port` | `MONEYREDUX_PORT` | `port` | random free port standalone, `8080` server |
| Data folder | `--data-dir` | `MONEYREDUX_DATA_DIR` | `data-dir` | per-user app-data folder (Data folder, below) |
| Log folder | `--log-dir` | `MONEYREDUX_LOG_DIR` | `log-dir` | `logs` inside the data folder |
| Properties file | `--config` | `MONEYREDUX_CONFIG` | | `money-redux.properties` in the working folder, if present |
| Shutdown grace | `--shutdown-grace` | `MONEYREDUX_SHUTDOWN_GRACE` | `shutdown-grace` | `15` seconds (10 to 30); standalone only |
| Open window | `--open-window` | `MONEYREDUX_OPEN_WINDOW` | `open-window` | `true`; `false` starts the server without a window; standalone only |
| New window | `--new-window` | `MONEYREDUX_NEW_WINDOW` | `new-window` | `false`; `true` makes a launch that finds a window open open another one, instead of bringing it forward; standalone only |
| Allowed networks | `--allowed-networks` | `MONEYREDUX_ALLOWED_NETWORKS` | `allowed-networks` | `127.0.0.0/8,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,169.254.0.0/16,fc00::/7,fe80::/10`; server only |
| Trusted proxies | `--trusted-proxies` | `MONEYREDUX_TRUSTED_PROXIES` | `trusted-proxies` | none; server only |
| Allowed host names | `--allowed-hosts` | `MONEYREDUX_ALLOWED_HOSTS` | `allowed-hosts` | none; server only |
| Allow a shared data folder | `--allow-shared-data-dir` | `MONEYREDUX_ALLOW_SHARED_DATA_DIR` | | `false`; `true` accepts a configured data folder that group or others can write to; server only, and never read from the properties file |
| Allow plain secrets | `--allow-plain-secrets` | `MONEYREDUX_ALLOW_PLAIN_SECRETS` | | `false`; `true` lets any admitted client send and receive passwords and keys over plain HTTP; server only, and never read from the properties file |
| Machine key file | `--book-key-file` | `MONEYREDUX_BOOK_KEY_FILE` | `book-key-file` | none; the file holding the machine keys that unlock encrypted books at start; a relative path is taken from the working folder; server only |
| OIDC issuer | `--oidc-issuer` | `MONEYREDUX_OIDC_ISSUER` | `oidc-issuer` | none; the provider people can sign in through ([Single sign-on](#single-sign-on-oidc), below); server only, as are the next three, and all four are needed or none |
| OIDC client id | `--oidc-client-id` | `MONEYREDUX_OIDC_CLIENT_ID` | `oidc-client-id` | none |
| OIDC client secret file | `--oidc-client-secret-file` | `MONEYREDUX_OIDC_CLIENT_SECRET_FILE` | `oidc-client-secret-file` | none; the file holding the client secret; a relative path is taken from the working folder |
| OIDC allowed users | `--oidc-allowed-users` | `MONEYREDUX_OIDC_ALLOWED_USERS` | `oidc-allowed-users` | none; the `sub`s that may sign in, separated by commas, or `*` for everyone the provider lets in |

A bad setting stops the server with a reason code and the setting's name, never its value.

## Data folder

| Platform | Default data folder |
|---|---|
| Windows | `%LOCALAPPDATA%\MoneyRedux` |
| macOS | `~/Library/Application Support/MoneyRedux` |
| Linux | `$XDG_DATA_HOME/money-redux` (`~/.local/share/money-redux` if `XDG_DATA_HOME` is not set) |
| Container | `/data` |

Early builds used a folder named `money-redux` on Windows and macOS. It is no longer read, and nothing in it is
migrated or deleted. When moving from an early build:

- Close the early build's windows, and wait for it to stop, before starting the new one. The two use different lock
  files, so the new one does not find the early build still running and starts a second server.
- To keep using the old folder, point `--data-dir` at it.
- Otherwise delete it once nothing in it is needed. If an import was interrupted it can still hold a working copy of
  the Money file, and the app no longer clears that away: only a start with `--data-dir` pointing at the folder does.

In both modes, before anything else is written (decision: `docs/architecture.md`, Data folder), the default per-user
data folder is created owner-only (`rwx------`, or an owner-only ACL on Windows), and an existing one is restricted
again. A configured data folder is never changed: a missing one is created owner-only, and one that group or others
can write to stops startup with `config.invalid` (`DATA_DIR_NOT_PRIVATE`, `data-dir`). A default path that is a
symbolic link is treated like a configured folder, and a missing folder named through `..` is refused
(`INVALID_VALUE`).

On Windows, "others can write to" means that the folder's permissions let an account write to it, or change who may,
apart from its owner, the account the app runs as, SYSTEM, Administrators and CREATOR OWNER. A folder under your user
profile normally passes. One made elsewhere, such as at the top of a second drive, often lets Authenticated Users
change it. To make it private, run these two commands in Command Prompt. The first drops the permissions set on the
folder itself, which the second would otherwise leave in place:

```
icacls "D:\MoneyData" /reset
icacls "D:\MoneyData" /inheritance:r /grant:r "%USERNAME%:(OI)(CI)F" /grant:r "*S-1-5-18:(OI)(CI)F" /grant:r "*S-1-5-32-544:(OI)(CI)F"
```

Files already in the folder that have permissions of their own keep them. A drive that keeps no permissions, such as
a FAT or exFAT one, is not refused.

In the container, `/data` is owner-only in the image, so a named volume passes. A bind-mounted host folder keeps its
own mode: if startup stops with `DATA_DIR_NOT_PRIVATE`, make it owner-only on the host (`chmod 700 <folder>`, owned
by uid 10001). Under rootless Podman or Docker the container's uid 10001 is a different host uid: with Podman, set
the owner with `podman unshare chown 10001:10001 <folder>`; with rootless Docker, the owner is the first subordinate
uid in `/etc/subuid` for your user, plus 10000. Removing only the write bits (`chmod go-w`) passes the check, but other local users can then still
read the book. The container's user must be able to write to the folder: on a root-owned volume startup stops when
the log folder is made (`server.start_failed`). Where group write access is intended (a volume a platform makes
group-writable for the app's group, such as Kubernetes `fsGroup`), set `MONEYREDUX_ALLOW_SHARED_DATA_DIR=true` (or
`--allow-shared-data-dir=true`; the properties file, which can sit in the data folder, cannot set it): server mode
then accepts the folder and logs the warning `server.data_dir_shared` at every start. Standalone has no such
setting.

### The list of books

Decision: `docs/architecture.md`, Several books. Code: `BookList`, `Books`, `BooksHandler`. In the web app, the book menu
in the header leads to the list, to a new book and to closing the one in use. A book is in the list because it was made
or, in standalone, opened from its file with the routes below, was the one `book-file` named at some start, or was found
in `books/` when the list was made again.

- **A server opens every book in the list at start**, if it is in the data folder or `book-file` names it. The encrypted
  ones start locked, unless a machine key opens them. One that cannot be opened is listed with its problem
  (`book.failed` has the reason) and does not stop the others, or the server. For now, everyone with an account can open
  every one of them.
- **Standalone has one open at a time**: the one `book-file` names if it is set, else the one used last, else the list if
  that one was closed on purpose. `POST /api/books/{id}/open` opens another in its place, which a server does not have. Its only book still stops the start if it cannot be opened.
- **`POST /api/books/{id}/close`** closes a book: in standalone in every window, on a server only for you. There it stays
  open for the others, and your next window or sign-in shows the list. That a window is new is seen by
  `GET /api/book/state` and `/api/ws` naming no book: after a close they answer 400 `BOOK_NOT_NAMED`, even with a single
  book, until you use one again.
- **A request names its book** by id in the header `X-MoneyRedux-Book`, and a WebSocket in its address
  (`/api/ws?book=<id>`). With a single book neither is needed, so scripts written for one go on working. With more, a
  request that names none answers 400 `BOOK_NOT_NAMED`. On a server only the books you may open count. `/api/books`, `/api/health`, `/api/session`, `/api/about` and the sign-in are for no
  book and ignore it.
- **An import's working files** are in `import-tmp/<id>/` in the data folder, and one import runs at a time in the whole
  server (409 `IMPORT_ELSEWHERE`).

- **`books.json`** in the data folder lists the books, each with an id the app makes, its name and where its file is, and
  holds the book each person used last, and on a server who may open each (below). Only the app's user can read it. **The names are not encrypted**, so that they can be shown while
  a book is locked. An encrypted book's name is added when it is first opened.
- The first start makes it, with the book already in use where it is, and the empty folder `books/` for further books.
- **If it is damaged the app does not start** (`books.file_failed`, with `UNREADABLE` or `INVALID`). Put it back from a copy
  of the data folder, or delete it: the next start makes it again from the `book-file` book and those in `books/`. It logs
  the warning `books.list_remade` with how many it found, and `books.name_not_read` for each whose name it could not
  read. The books themselves are not touched. A book that is somewhere else is listed again when `book-file` names it.
  On a server nobody may then open the books until someone types the code in `books-code.txt` (below).
- `books.file_failed` with `WRITE_FAILED` stops only a start that has to make the file, or that finds one others can read
  and cannot make it private again. Later the app goes on, and writes the file again with the next change.
- `GET /api/books` gives the id, name and state of each book, on a server of those you may open, and
  which one a new window shows (`current`). It does not say where a book is, but for one thing: in standalone, `folder` is
  the folder of a book outside the data folder, and `newBookFolder` that of a book still to be made there. The states are `OPEN`, `REKEYING`, `LOCKED`, `CLOSED`, `DAMAGED`, `MISSING`, `UNREADABLE`, `IN_USE` (another
  app has it), `NOT_SERVED` (on a server: outside the data folder) and `NOT_MADE` (setup makes it).

### Making another book, and renaming one

- **`POST /api/books`** answers 201 with the `id` of a book that is still to be made. The routes of the first setup make
  it, when `X-MoneyRedux-Book` names that id: `POST /api/book/setup/plain`, or `/api/book/setup/key` and
  `/api/book/setup/encrypted` (which takes the `issuanceId` the first one answered), then `POST /api/book/new` with its name and base currency; or `POST /api/import`; or
  `POST /api/book/restore`. In standalone it closes the open book.
- **It goes in `books/<id>/`**, a folder only the app's user can read, made when the first file is written.
- **It is in the list once it has its name and base currency.** Until then only whoever began it can use it, `GET /api/books` does
  not show it, and a request that names no book is never for it. On a server its maker is then the only one on its list.
- **You make one book at a time.** Another `POST /api/books` gives up one you had not finished, and so does
  `POST /api/books/{id}/cancel`: what it had made is deleted. Both answer 409 `BOOK_BUSY` while an import is making it.
- **An interrupted setup is deleted** as the app stops, or by the next start, which logs `books.unfinished_deleted` with
  how many there were. It goes by the file `setup-unfinished`, which is in the folder until the book is finished:
  do not put one in the folder of a book. Files the app does not know are left, with their folder, and so is a book that
  another app has open. If the app was killed just as an encrypted book was to be finished, the book is kept, as it
  cannot be looked into: it is in the list, and asks for its name once unlocked.
- **A finished book is not lost if `books.json` cannot be written.** Its folder has the file `setup-finished` until the
  list is saved, and the next start adds such a book. On a server it is then for nobody until the code in
  `books-code.txt` is typed.
- **`PUT /api/book/name`** with `{"name": …}` renames the open book, for anyone who may open it, with the rules of setup:
  not blank, at most 100 characters.

### A book anywhere on the PC (standalone)

Code: `FileChoices`, `ChosenBooksHandler`, and in `standalone/` `FileDialog` and `PlaceRisks`. A server has none of these
routes (404 `NOT_FOUND`).

- **`POST /api/file-choices`** with `{"kind": "BOOK"}` or `"FOLDER"` has the app show the system's dialog on this PC, and
  answers 201 at once with an `id` and the state `ASKING`. `GET /api/file-choices/{id}` then says what became of it:
  `CHOSEN`, with the `folder` and, if the app can tell that it is a bad place for a book, a `risk` (`NETWORK` or
  `SYNCED`); `CANCELLED`; or `FAILED` (`window.file_dialog_failed` in the log). The path stays in the server. One dialog
  is open at a time (409 `FILE_DIALOG_OPEN`); `POST /api/file-choices/{id}/cancel` closes it, as does a stop of the app.
- **`POST /api/books/from-file`** with `{"choice": "<id>"}` opens the book whose file was chosen, where it is, puts it on
  the list (`books.file_added`) and closes the one that was open. One on the list already is just opened.
- **`POST /api/books/in-folder`** begins another book, as `POST /api/books` does, in a new folder `Money Redux` (or
  `Money Redux 2`, and so on) in the folder chosen.
- **`POST /api/books/{id}/found`** opens a missing book of the list from the file chosen (`books.found`).
- **The list is written first:** if `books.json` cannot say for sure where the book is, opening and finding one answer
  500 `INTERNAL_ERROR` (`books.file_failed`). Nothing has changed then, and the same choice can be sent again.
- **What is refused,** with 409 and nothing changed: a file that is no book, such as a Microsoft Money file, or is damaged (`BOOK_FILE_NOT_A_BOOK`), that
  another app has open (`BOOK_FILE_IN_USE`) or that cannot be opened (`BOOK_FILE_UNREADABLE`; `book.failed` has the
  reason); one that may be an encrypted book but has no `.keys` file beside it (`BOOK_FILE_NO_KEYS`; send
  `"withoutKeyFile": true` to go on, and unlock it with its recovery key); a folder that cannot be written in
  (`FOLDER_NOT_WRITABLE`); and a place that the app, or uninstalling it, may delete, or a file that only goes
  with a book, such as its log (`PLACE_RESERVED`). To open a
  `.replaced-` copy that a restore kept, first copy it, with its `.keys` file, under another name.
- **A book still being made there** is noted in `books.json` as `making`, with its place, so that the next start can delete
  what an interrupted setup left. Its `setup-unfinished` file holds the same id: a start deletes or lists nothing there
  without it. The note stays while the drive is not there; `chosen` tells whether it is. An older version of the app does
  not start with a list that has such a note: start this version once more with the drive connected, which drops it.
- **The risks** are told by what the system says of the drive (and, on Windows, of the folder: the Cloud Files API), by the
  names of the usual sync folders, and by the files some services keep in theirs. None found does not mean that there is
  none.

### Deleting a book, and taking one off the list

- **`POST /api/books/{id}/delete`** with `{"name": …, "password": …}` deletes a book for good. `name` is the book's name
  as the list shows it, typed again; it is not looked at while the list has none. `password` is needed for an encrypted
  book: its own or, on a server, your sign-in password if that unlocks it. Wrong ones are throttled as at an unlock.
- **It is refused** while an import, a re-key or a restore runs in the book (409 `BOOK_BUSY`), on a server while anyone else is on its
  list (409 `BOOK_SHARED`), if its file is a symbolic link (409 `BOOK_IS_LINK`), and if another app has it open or it cannot be read (409
  `BOOK_OPEN_FAILED`). Nothing has changed then.
- **What goes:** the book, its `-wal`, `-shm` and `-journal`, its `.keys` and the copies of that, `.rekey` and other unfinished copies,
  the `.replaced-<UTC time>` book that a restore kept, and the folder `books/<id>/` if it is then empty. **What stays:** your
  backups, books a restore set aside (`.set-aside-<UTC time>`), `.keys.unused`, the
  empty `.in-use` lock file of a book that is not in a folder of its own, and every file the app does not know.
  `GET /api/books/{id}/deletion` says beforehand how many books set aside there are (`setAside`), and whether a
  password is needed (`passwordNeeded`). The files are removed, not overwritten.
- **A locked, damaged or missing book can be deleted too**, and in standalone one that is not open. If the key file of an
  encrypted book is lost, unlock it with the recovery key and change the password first.
- **If the app stops halfway, or a file cannot be deleted** (500 `BOOK_DELETE_PENDING`), the book is off the list and the next
  start goes on. The log says `books.deletion_pending`, with `book.cleanup_failed` or `book.failed` for the reason, and
  `books.deletions_finished` once it is done. Do not put another book at that place before then: it would be deleted.
  If a start cannot write `books.json` after it has finished a deletion, it stops.
- **`POST /api/books/{id}/forget`** takes a book off the list in standalone, and leaves all of its files where they are.
  It is closed first, in every window. It is listed again by a start whose `book-file` setting names it.

### Who may open a book

Server mode only. Each book in `books.json` lists the people who may open it. For anyone else it does not exist: it is
not in their list, and each of its routes and its live connection answer 404. Being on the list does not unlock an
encrypted book, which still needs its password. That there is some book you may not open, though not which, shows in two
places: an account that is the only one on a book cannot be removed, and the app asks for a code while a book has nobody.

- **After an upgrade** from a version without these lists, everyone who has an account may open the books that are there.
  People who signed in to a book through an OIDC provider are added when it is first open.
- **A new account is on no list.** The first account, made with the server's code, is on every book's. Whoever makes a
  book is the only one on its list.
- **Anyone on a book's list can share it**, and take people off it, themselves included; not the last one
  (409 `BOOK_LAST_PERSON`). An account that is the only one on some book cannot be removed (409 `USER_LAST_ON_BOOK`).
  Taking someone off closes their windows on the book, and their sign-in password no longer unlocks it. Replace the
  recovery key and the password too if they know the book's password and could have a copy of its files.
- **Settings → People** lists who can open the current book and lets them add or remove people. `<id>` in these
  routes is the book's, from `GET /api/books`:
  - `GET /api/books/<id>/people` gives the `people` on the list and the `others` it could be shared with, each with an `id` and a name. Someone whose OIDC
    provider gives no name is shown by their `sub`, as nobody could tell who it is otherwise.
  - `POST /api/books/<id>/people` with `{"id": …, "ownPassword": …}` adds someone, and `POST /api/books/<id>/people/remove` takes them
    off. `ownPassword` is your own sign-in password; leave it out if you signed in through an OIDC provider.
- **If the list was lost** and made again, nobody is on it. The start writes a one-time code to `books-code.txt` in the
  data folder, readable by the server's user only, and logs the warning `books.nobody` with the number of books.
  Someone signed in sends it to `POST /api/books/code` as `{"code": …}`, and may then open every book that has nobody. In
  a container: `docker exec money-redux cat /data/books-code.txt`. The file is deleted once the code is used, and each start
  writes a new one until then. The same happens to a book that a changed `book-file` adds to the list, if the accounts
  file is replaced by an older copy without the people on a book, and if single sign-on is turned off, or
  no longer lets them in, when only people who used it are on one. With no account and no OIDC provider there is no
  code: the first account gets every book. The list counts as lost only if the folder `books/` is there, so copy that folder
  too, even if it is empty: without both, the start takes the server for one from before the lists.

### Crash files

Decision: `docs/schema-design.md` D18.7. A Java crash file (`hs_err_pid*`) holds the arguments, the environment and
some memory; a core dump holds everything, the book's key included. Neither goes in the log folder, and unlike the
logs neither is safe to share: **never paste or attach anything from `crash/` to an issue.**

- At start the server makes an owner-only `crash/` folder in the data folder, or restricts the one there. If it
  cannot (something else has the name, a symbolic link included), it logs the warning `server.crash_dir_unusable`
  and goes on. Fix it then: Java follows a link named `crash`, so a crash file may land where others can read it.
- A crash in Java's compiler can also write a replay file (`replay_pid*`), which is just as private.
- The container image starts Java with `-XX:ErrorFile=/data/crash/hs_err_pid%p.log`, the same for
  `-XX:ReplayDataFile`, and core dumps off
  (`ulimit -c 0` and `-XX:-CreateCoredumpOnCrash`). The path stays `/data/crash` if `MONEYREDUX_DATA_DIR` is changed.
  Java is process 1 there, so a new crash file replaces the last one.
- The Windows installer's launcher passes both options, pointing at `%LOCALAPPDATA%\MoneyRedux\crash`, and
  `-XX:-CreateCoredumpOnCrash`. As in the container, the path stays there if the data folder is changed; if that
  folder was then never made, Java puts a crash file somewhere else, such as the current or temporary folder.
- From the jar, pass both options and `-XX:-CreateCoredumpOnCrash` yourself and run `ulimit -c 0` first ([Running the
  jar](../README.md#running-the-jar)). The JVM does not make the folder: if it is missing, the crash file goes to the
  current folder.
- No heap dump option is set. Never enable one on a real book: a heap dump holds the key and the data.

## Server mode access

Decisions: `docs/architecture.md`, Server mode access. Everyone these rules admit must also sign in (Sign-in, below).
Server mode binds
`0.0.0.0:8080` by default, and `ServerGuard` refuses, before any route runs (API, WebSocket and static UI alike), every request that
does not come from the household network:

- **Client address.** The connection's peer, or, when the peer is in `trusted-proxies`, the rightmost address in
  its `X-Forwarded-For` that is not itself a trusted proxy. It must be in `allowed-networks`, else 403
  `CLIENT_NOT_ALLOWED`; so must a trusted proxy's request that has no readable `X-Forwarded-For`. A request from a
  peer that is not a trusted proxy but carries `X-Forwarded-For`, `Forwarded` or `X-Real-IP` gets 403
  `PROXY_NOT_TRUSTED`: list the proxy's address in `trusted-proxies`.
- **Proxy requirements.** A trusted proxy's word is taken, so the proxy must append the address it saw the
  request come from to `X-Forwarded-For` (nginx: `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;`
  Caddy and Traefik do it by default), not pass the client's header through unchanged. Earlier entries, which a
  client can write, are skipped because the rightmost untrusted address wins. List only the proxies' own
  addresses in `trusted-proxies`, never a range with clients in it: a client at a trusted address can claim any
  address. In a chain of proxies, list every one you control between the client and the app, each appending what it
  saw: an unlisted proxy inside an allowed network is taken for the client.
- **Proxy access logs.** The app does not log search text, but a proxy's access log normally records the full request
  address. Search queries put payee names and memo words in `?q=`, so the access log can hold them. To leave the query
  string out in nginx, use `$uri` instead of `$request_uri` in the log format:

  ```
  log_format moneyredux '$remote_addr - $remote_user [$time_local] '
                        '"$request_method $uri $server_protocol" $status $body_bytes_sent';
  access_log /var/log/nginx/access.log moneyredux;
  ```

- **WebSocket through a proxy.** The proxy must pass the upgrade of `/api/ws` on (nginx: `proxy_http_version 1.1;`,
  `proxy_set_header Upgrade $http_upgrade;` and `proxy_set_header Connection "upgrade";` Caddy and Traefik do it by
  default). A window without its WebSocket cannot learn that the book was locked, so after 10 seconds it stops
  showing the book until it has one (D18.4).
- **Host.** An IP literal, a single-label name, a name under `.local`, `.home.arpa` or `.internal`, or one of
  `allowed-hosts` (exact names, no port), else 403 `HOST_NOT_ALLOWED`. A reverse proxy that passes the browser's
  own name through needs that name listed. A proxy that replaces `Host` (nginx's default sends the upstream
  address) hides the browser's name from this check, so it must itself refuse names other than its own before
  forwarding (in nginx, a default `server` that returns 444), pass `Host` through (`proxy_set_header Host
  $http_host;`), or send the browser's name in `X-Forwarded-Host` (`proxy_set_header X-Forwarded-Host
  $http_host;`). Use `$http_host`, not `$host`: `$host` drops the port, so on a non-default port (`https://nas:8443`)
  the Origin check below would refuse the app's own writes. A
  trusted proxy's `X-Forwarded-Host` must pass the same check and hold one name, else 403 `HOST_NOT_ALLOWED`; from
  any other peer it is ignored.
- **Origin.** A request that can change data (any method but `GET`, `HEAD` and `OPTIONS`, so the multipart import
  upload too) and every WebSocket upgrade must come from the server's own origin, else 403 `ORIGIN_NOT_ALLOWED`:
  this stops a page on another site, open in a household member's browser, from sending one to an address it
  guesses. `Origin` must equal the server's own origin, ignoring case: the scheme of the connection (`http`) or a
  trusted proxy's `X-Forwarded-Proto`, and the host and port of `Host` or a trusted proxy's `X-Forwarded-Host`.
  So a proxy that replaces `Host` must send `X-Forwarded-Host` (with the port: `$http_host`) or pass `Host`
  through, and a proxy that adds TLS must send `X-Forwarded-Proto` (nginx: `proxy_set_header X-Forwarded-Proto
  $scheme;` Caddy and Traefik do it by default), or the app's own writes are refused. A trusted proxy's
  `X-Forwarded-Proto` must hold one value; from any other peer it is ignored. `Origin: null` needs `Sec-Fetch-Site: same-origin`. A request
  with no `Origin` (curl, a script: browsers always send one here) is accepted unless `Sec-Fetch-Site` says it
  crosses origins.

- **Trusted proxies on the same host only.** The app serves plain HTTP and cannot see whether the hop from a
  proxy to it is protected, and it takes a trusted proxy's `X-Forwarded-Proto: https` as proof that passwords and
  keys travel encrypted (Secrets over TLS, below). So list in `trusted-proxies` only a proxy on the same host as the
  app: loopback, or a container network on that host. A proxy on another machine must reach the app over a protected
  link, such as a VPN or TLS between the two machines; providing it is the operator's job. A proxy on the same host
  that adds no forwarding header at all makes every request look like loopback, so list it too.

The two network settings are comma-separated IP addresses or CIDR ranges; setting `allowed-networks` replaces the
default list. Names are never looked up. The default admits any private address, not only the household's: if a
guest, IoT or other private network can reach the server, set `allowed-networks` to the household's own ranges
(for example `192.168.1.0/24,127.0.0.1`), or keep the port reachable from the household network only. Widening `allowed-networks` beyond the household's own addresses (for
example `0.0.0.0/0`) lets whoever can reach the port try to sign in.

## Sign-in

Decision: `docs/architecture.md`, Sign-in. Server mode only: each person signs in with a name and a password, or through
an OIDC provider if one is set (Single sign-on, below). Code:
`SignIn`, `UserAccounts`, `Sessions`, `SignInHandler`.

- **The first account.** While there is no account, each start writes a one-time code to `sign-in-code.txt` in the data
  folder, readable by the server's user only, and logs the warning `server.first_account_needed`. Open the app in a
  browser and type the code with a name and a password. In a container:
  `docker exec money-redux cat /data/sign-in-code.txt`. The file is deleted once the account is made.
- **Other people.** *Settings → People* lists the accounts, and adds and removes them, after you type your own
  password. There are no roles. A new account can open no book until someone shares one with it
  ([Who may open a book](#who-may-open-a-book)). Removing an account signs that person out everywhere and takes them off every book. Their own settings stay in the books for if the name is added again.
- **Your own password.** *Settings → People → Change your password*, on your own line, takes the password you have now and the
  new one twice. Your sessions elsewhere end; the browser that made the change stays signed in, with a new cookie (the old one stops working ten
  seconds later).
- **Unlocking the book when you sign in.** After a restart an encrypted book is locked until someone types its password.
  *Settings → People → Unlock the book when you sign in* lets your own password do that too: turn it on with your
  password and the book's. From then on, signing in opens a locked book for everyone on its list, also after *Lock now*. It follows a change of
  your password, and ends when your
  account is removed or taken off the book, when the recovery key is replaced, when the book's password is changed with the recovery key, and
  when a backup is restored; turn it on again afterwards. Whoever gets the book and its `.keys` file, from a copy of the data
  folder for example, can then guess at your sign-in password as well as the book's, so it must be a strong one. A
  backup made with *Settings → Backup* does not hold it. For a server that must open the book with nobody there, use a
  machine key (below).
- **A password needs TLS or loopback** (Secrets over TLS, below). From another machine over plain HTTP nobody can sign
  in: put a proxy that adds TLS in front, or accept the risk with `allow-plain-secrets=true`. In a container even the
  host's own browser is another machine, because its requests arrive from the container network's gateway.
- **Forgotten passwords.** A password cannot be changed without the current one, even where you are still signed in.
  Someone else who can sign in removes the account, adds it again and shares their books with it. If nobody can, or the
  account is the only one that may open some book, stop the
  server, delete `sign-in.json` from the data folder and start it: it writes a new code for a first account, which may
  open every book. Everyone else needs a new account too, and is on no list. The books
  are not touched, and an encrypted book still needs its own password.
- **`sign-in.json`** holds the names and Argon2id hashes of the passwords, readable by the server's user only. It is not in the book or in
  a backup made with *Settings → Backup*, so a server restored on a new machine starts with a first account again. A
  copy of the whole data folder does hold it. The names, not the passwords, are also in the book and its backups, beside each
  person's settings, and stay there after an account is removed. If it is damaged the server does not start (`sign_in.file_failed`).
  If the data folder cannot be synced after a change (`sign_in.file_not_synced`), the change is in use, but a power cut
  could undo it, and *Settings → People* says so. The server tries again at the next change and at a clean stop, and logs
  `sign_in.file_synced` when it succeeds. A restart does not check, so the warning is gone after one either way.
- **Sessions** end 12 hours after the last request, 30 days after signing in, at a sign-out and at a restart of the server.
- **A host name of its own.** Browsers do not keep cookies apart by port, so any other service on the same host name
  receives this app's session cookie and could use it. Give the app its own name in the proxy (such as
  `money.example.lan`), unless you trust everything else on that name.
- **One server per data folder.** A second one, even with another book, logs `server.data_dir_in_use` and exits.
- **Monitoring.** Point a monitor at `GET /api/health`: it answers 200 with `status` and `mode` without a session
  (the network, `Host` and `Origin` rules still apply). Every other `/api/` route, except those needed to sign in,
  answers 401. A script signs in with `POST /api/sign-in` (`{"name": …, "password": …}`) and sends the cookie it gets.
- **Several tabs, one cookie.** The web app sends the `X-MoneyRedux-Session` of the first answer it got with every request,
  and one that is not the cookie's gives 401: another tab has signed in since. A script can leave it out.

### Single sign-on (OIDC)

Optional, and off by default: people can also sign in through an OpenID Connect provider, such as Authelia, Authentik,
Keycloak, Pocket ID or Google. Local accounts go on working beside it. Code: `Oidc`, `OidcProvider`, `OidcSettings`.

1. **At the provider**, register a client (an application) for the app: confidential (with a client secret), with the
   authorization code flow and PKCE (`S256`), the scopes `openid` and `profile`, and ID tokens signed with an `RS`, `PS`
   or `ES` algorithm. `HS256` is refused: in Authentik, choose a signing key. The redirect URL is the address people
   open the app at, followed by `/api/sign-in/oidc/callback`, for example
   `https://money.example.lan/api/sign-in/oidc/callback`; register one for each address in use. If the provider asks how
   the client authenticates at the token endpoint, choose `client_secret_basic`. `client_secret_post` works only if it
   is the one kind the provider offers at all.
2. **Save the client secret** to a file, alone, that only the server's user can read (`chmod 600`; in the container,
   owned by uid 10001), in a folder nobody else can change: the server checks the file, not the folder. The server stops
   with `OIDC_SECRET_FILE_NOT_PRIVATE` if group or others can read or write it, and with `OIDC_SECRET_FILE_UNUSABLE` if
   it is missing, empty or over 4 KB. On Windows the permissions are not checked. The secret itself is in no flag or
   variable, as those show up in `docker inspect` and process listings.
3. **Set the four settings.** `oidc-issuer` is the provider's issuer exactly as its `/.well-known/openid-configuration`
   says, a final `/` included. It must be `https`, unless it is on the server's own loopback address. If one of the four
   is missing the server stops with `OIDC_INCOMPLETE` and names it.
4. **Decide who may sign in**, with `oidc-allowed-users`. List the people's `sub`s, or give `*` for everyone the
   provider lets use this client. A `sub` is the id the provider gives a person, often not their name or email address;
   the provider's administration pages show it, or say what it is made from. Use `*` only if the provider is the
   household's own, or limits by itself who may use the client: with Google, `*` is everyone with a Google account who
   can reach the server. Whoever signs in can open no book until someone shares one with them.

What to know:

- **It does not unlock the book.** The app never sees the password typed at the provider. An encrypted book that is
  locked needs its own password, or a machine key (below) for a server that opens it with nobody there.
- **No password here.** Someone who signs in this way is not in the list of *Settings → People*, and cannot add or
  remove people there, as that asks for one's own password. A book can be shared with them once they have signed in, and
  they can share the books they may open. They have their own language and date settings.
- **A proxy's access log** records the address the browser comes back to, with a one-time code in it. The code is of no
  use without the client secret and what this server keeps in memory.
- **It needs TLS or loopback**, as signing in with a password does (Secrets over TLS, below).
- **Taking someone's access away.** Remove them at the provider or from the list, then restart the server: the app does
  not hear of a change at the provider, and a session lasts up to 30 days. Signing out here does not sign out of the
  provider.
- **When the provider is down** nobody can sign in through it, but local accounts still can. If there is none, make the
  first one with `sign-in-code.txt` (above), which is written until there is.
- **A provider with a certificate of its own** (a private CA): Java must trust the CA. Add it to a trust store and name
  that with `-Djavax.net.ssl.trustStore=<file>`, in the container through `JAVA_TOOL_OPTIONS`.
- **What the app keeps** is the `sub` and the name the provider gives, in `books.json` and in the book beside the person's
  settings, so also in its backups. No token is kept. The issuer is not kept, so with another provider, someone there who has the same
  `sub` gets those settings and may open the same books.
- **When it fails**, the screen says so in general and the log says why, as `sign_in.oidc_failed` with `oidc_reason`:

| `oidc_reason` | What to look at |
|---|---|
| `PROVIDER_UNREACHABLE` | The provider is down, slow, or its name or certificate is not known to the server; `status` is its answer, if there was one |
| `DISCOVERY_INVALID` | `oidc-issuer` is not the issuer (`status=404`), or an address the provider gives is not `https` |
| `ISSUER_MISMATCH` | `oidc-issuer` differs from the issuer the provider names, often by a final `/` |
| `STATE_MISMATCH` | It took over ten minutes, was finished in another browser or tab, or the server restarted meanwhile |
| `PROVIDER_REFUSED` | The provider sent the browser back without a sign-in: cancelled, or not allowed there |
| `TOKEN_REFUSED` | The client id, the client secret or the redirect URL is not what the provider has, or it expects this client to use `client_secret_post` (step 1) |
| `TOKEN_INVALID` | The ID token did not pass the checks: an `HS256` signature, or clocks more than a minute apart |
| `USER_NOT_ALLOWED` | The person's `sub` is not in `oidc-allowed-users` |

## Secrets over TLS

Decision: `docs/schema-design.md` D18.5. In server mode a password or a key must not cross the network in clear, in a
request or in a response. Every route that carries one (signing in, with a password or through an OIDC provider, the
first account, adding and removing accounts, sharing a book and taking someone off it, the code for books that nobody
may open, letting a sign-in password unlock the book, unlock, setup, encrypt, remove
encryption, change password, replace the recovery key, *Show recovery key*, the machine key, every import of a Money
file, with a password or without, the claim and confirmation of its recovery key, backup, export and restore, and *Lock now*,
which only a window that could unlock again may use) answers 403 `SECRET_NEEDS_TLS` unless:

- the client is loopback (the app on the server itself), or
- the request came through a proxy listed in `trusted-proxies` that sent exactly one `X-Forwarded-Proto`, `https`.
  From any other peer `X-Forwarded-Proto` is ignored, so a LAN client cannot claim it.

`GET /api/book/state` says in `secretsAllowed` whether this client may send one, and the screens say so instead of
asking for a password. The opt-out `allow-plain-secrets=true` lets every admitted client send them over plain HTTP.
It is taken only from the flag or the environment, never from `money-redux.properties`, and while it is set the
server logs the warning `server.plain_secrets_allowed` at every start.

`BOOK_KEY_FILE_MISSING` and `BOOK_KEY_FILE_INVALID` (the book's `.keys` file is missing, or damaged or another
book's) reach only a loopback client; any other client is told `UNLOCK_FAILED`, and the log has the real reason.

## Machine key file

Decision: `docs/schema-design.md` D18.5. Optional, for a server that restarts unattended. An encrypted book starts
locked, and someone unlocks it in the browser; with a machine key file the server unlocks it by itself at start.

1. Unlock the book, then in *Settings → Security → Machine key* make a machine key (the password is typed again).
   It is 32 random bytes with its own wrap in the book's key file, shown once, as 14 groups of four characters.
   Making another replaces it; *Revoke* removes its wrap, and the server then starts locked.
2. Save it to a file, alone (the download is exactly that), outside the data folder and outside every book's folder,
   readable by the server's user and writable by no one else. In a container, mount it as a secret.
3. Set `book-key-file` to that file's path (flag, `MONEYREDUX_BOOK_KEY_FILE` or `money-redux.properties`).

**For another book**, make its machine key in the same way, with that book open, and add it to the same file on a line of its
own. The order does not matter, and nothing says which key is which: at start the server tries each on every encrypted book.
A book with no key in the file starts locked, so some can open by themselves while others wait for their password. When a
book's key is replaced, replace its line; one that is left behind opens nothing. A file with a single key may break it over
several lines; with more than one, each needs to be whole on its line. Lines that are neither blank nor a key, a comment for
example, are ignored, and the log says how many there are (`server.book_key_file_lines_invalid`, never what they say). The
file may be up to 64 KiB.

Before the file is read, the server checks it, and stops with `config.invalid` (`book-key-file`, never the path) if:
it is missing or not a regular file (`BOOK_KEY_FILE_UNUSABLE`); it is inside the data folder or the folder of any book in
the list, even one this server does not open, as given or with links followed, where a backup of one would carry both
(`BOOK_KEY_FILE_IN_DATA_DIR`); or group or others can write to it (`BOOK_KEY_FILE_NOT_PRIVATE`). No book can be opened
until that is put right: for a wrong place, move the file and change `book-key-file` to match. Versions before 0.3 did not
look at the folders of the other books, so check the file's place before upgrading. If group or others can read it, it logs the warning
`server.book_key_file_readable` and goes on: Docker and Kubernetes mount secrets readable by all, and the container
has one user. Where there are no POSIX permissions (Windows) the permission checks are skipped. If the file's
contents do not unlock a book (a damaged file, or a key that was revoked or replaced), the server logs
`book.unlock_failed` and that book starts locked; browser unlock still works. The keys are read into byte arrays and
zeroed after use; they are never in a flag or the environment, which show up in `docker inspect` and process listings.

Replacing a book's recovery key (*Settings → Security*) keeps its machine key if the file still holds it: the server reads
the file again then. If it does not (or `book-key-file` is not set), the screen says before the change that the machine
key will stop working; make a new one afterwards. A file that is missing or refused still stops the next start, as
above: put it right, or remove `book-key-file`, before restarting. Changing the password keeps the machine key, except
when it is changed with the recovery key.

**What it protects.** A stolen backup or a stolen book file on its own: neither holds a machine key. **What it does
not.** A stolen server, or a copy of its disk, with the key file on it: whoever has both can open the books whose keys
it holds, as the server does. Whoever reads a file with several keys has a key to each of those books. Keep the key file off
backups of the data folder.

**Going back to a version before 0.3.** It cannot read a file with several keys, and every book then starts locked. Put
back a file with only the key of the book that is to open by itself.

## Backup and restore

Decision: `docs/schema-design.md` D13. *Settings → Backup* makes one file, `money-redux-backup-<date>.age`, encrypted
with a backup password. It holds the whole book and, for an encrypted book, its key file. The server keeps no copy.

- **On a new machine:** start the app, choose *Restore from a backup* on the setup screen, and give the file, the
  backup password, and the book's password or recovery key.
- **Over the open book:** *Settings → Backup → Restore from a backup*. The replaced book is kept beside the new one, as
  `<book>.replaced-<UTC time>`, with its key file at `.keys` after that name. Only one is kept: the next restore over an
  open book deletes it once it has kept its own. If it cannot be deleted, the log says `book.cleanup_failed`, and the
  restore after that tries again.
- **Over a locked book**, whose password and recovery key are lost or which is damaged: *Restore from a backup* on the
  unlock screen. The locked book is set aside as `<book>.set-aside-<UTC time>`, with its key file and its `-wal`, and
  never deleted by the app. Nor, from then on, is a book that an earlier restore kept: it gets such a name too.
- **Over a plain book that is damaged, or a file that is no book:** the server starts and says so (`BOOK_DAMAGED`), and
  the only screen offers *Restore from a backup*. The file is set aside in the same way. The log says `book.failed`
  with the reason. If `book-file` names the wrong file, stop the server and correct it instead.
- **A book that cannot be opened for another reason** is not offered for replacement. A server starts without it and
  lists it with its problem; standalone does not start if it has no other book. It is in use, it may not be read, a migration failed, a newer SQLite than the app's wrote it (start the newer version of
  the app), or it is damaged but `book-file` is a symbolic link, which a restore does not replace (set `book-file` to
  the file itself). `book.failed` has the reason.
- **To go back to a kept book:** stop the server, move the book in use and its `.keys` away, and rename the kept book,
  and the files that begin with its name, to the book's name. Do not set `book-file` to the kept file instead: that
  lists it as one more book, and the one in use stays open for people to go on working in. A kept book that was not
  encrypted can be read by anyone who can read the folder: delete it when it is no longer wanted.
- **In server mode, an encrypted book's password** is asked for by a backup (`password`) and by a restore over the open
  book (`currentPassword`), and wrong ones count as failed unlocks. Without it they answer `BOOK_PASSWORD_NEEDED`, so a
  script that makes backups must send it. A restore over a locked book does not ask.
- The restored book has the password, recovery key and machine key it had when it was backed up. In server mode, nobody's
  sign-in password unlocks it until they turn that on again (Sign-in, above). If the server's
  machine key file holds a newer one, the next start is locked, until a new machine key is made.
- Any `age` tool opens the file with the backup password (`age -d`); inside is a zip with `manifest.json`, `book.keys`
  and `book.db`.

*Settings → Backup → Export this book* makes `money-redux-export-<date>.age` (`POST /api/book/export`), with an export
password. It holds the book's rows as JSON, for use without the app: `age -d` opens it, and inside the zip is
`tables/<table>.json` for each table. In server mode it asks for the book's password as a backup does.

- **The export password alone protects the rows,** also those of an encrypted book. For safe keeping, make a backup.
- **To restore one,** choose *Restore from a backup* and give the export password as the backup password. An encrypted
  book also needs its own password or recovery key, and stays encrypted with them.
- It does not hold the records of deleted rows, or the counts of past imports.

## Standalone lifecycle

Package `...server.standalone`; `Main` runs it in standalone mode. Server mode has none of it except the WebSocket.

- **Data folder.** Checked as in server mode (Data folder, above), with no opt-out.

- **Launch.** The server takes the lock file `money-redux.lock` in the data folder (an OS lock held for its whole
  life), binds the configured loopback host on a random free port, writes `port`, `pid` and the per-launch `token`
  into the lock file (owner-only), and opens a window on `/launch?code=<one-time code>`. The browser gets the
  `file:` URL of an owner-only page that redirects there, so the code never appears on a command line. The lock file
  is never opened through a link: a link, or anything else but a regular file, at that name stops the launch with
  `standalone.failed` (`LOCK_FAILED`).
- **Another book.** A second launch that names a book file (`--book-file`, its variable or property) first asks the
  running server whether a window would show another book (`POST /api/book-check`, token cookie, with the file's
  absolute path, which is never logged). If so it opens and brings forward nothing, and stops with `standalone.failed`
  (`OTHER_BOOK`, exit code 1). What counts is the book open now, which may not be the one the server was started with.
  With no book open the window shows the list, so the launch goes on. A launch that names no book is never refused. The
  installed Windows app has no console, so there the refusal shows only in the log.
- **Second launch.** When the lock is held, the launch reads the lock file. On Windows it first tries to bring the open
  window forward (One window, below). Otherwise it asks the running server for a launch code
  (`POST /api/launch-codes` with the token cookie), opens a window on it and exits. A lock file whose process died
  holds no OS lock and is taken over. A server already shutting down answers 503 `SHUTTING_DOWN`, so the launch
  waits and then starts a fresh one. A second launch waits at most 15 s for the running server to answer or let go
  of the lock, then stops with `standalone.failed` (`INSTANCE_UNREACHABLE`); launching again after that is safe. A
  window opened this way gets the same allowance to connect as the first window. On a clean shutdown the file is emptied, not deleted.
- **One window (Windows, issue #541).** A second launch asks the running server which windows it has
  (`GET /api/windows`, token cookie needed). If one is connected, the launch finds it through the Windows API, restores
  it if it is minimised, brings it forward and exits, opening nothing (`window.brought_forward`). It looks only at
  windows of the Edge process that runs on the app's own profile (Chromium keeps a hidden window named after the
  profile folder) and titled `Money Redux`; with several, the topmost one comes forward. If none can be brought forward
  within about two seconds, or the Windows calls fail, it logs `window.not_brought_forward` and opens a new window. A
  launch that finds a window announced but not yet connected waits for it, at most 10 s, so an impatient second click
  opens no second window. With no window connected, as in the shutdown grace, it opens one at once. The launch, not the
  server, brings the window forward, because Windows lets a program the user has just started take the foreground. On
  Linux and macOS a second launch opens another window, as before.
- **A second window on purpose.** `--new-window=true` (or the variable or property) opens another window on the running
  server. There is nothing in the app for it.
- **File dialog (issue #617).** The server shows it, not the page. On Windows it belongs to the topmost app window, found
  as above: it stays in front of it, and that window takes no input until it is closed, which a stop of the app does. On
  Linux and macOS it is Java's own, and needs a Java with `java.desktop` and a screen; without, it answers `FAILED`.
- **Taskbar identity (installed app on Windows).** Edge gives an app window an AppUserModelID of its own, and so its own
  taskbar icon. The installer sets the id `MoneyRedux.MoneyRedux` on the Start menu and desktop shortcuts
  (`build-installer.ps1`, through the MSI's `MsiShortcutProperty` table, as `jpackage` has no option for it), and the
  running server sets the same id on its windows. The window also tells Windows what
  a pin made from it should start: the launcher, with that window's data folder, log folder and book file where they are
  not the defaults, so the pin opens the same book. Edge sets
  its own id again when a new profile's icon is ready, so the server looks every 200 ms for 60 s after each window it
  announces. A failure is logged (`window.label_failed`) and leaves the window under an icon of its own. The plain jar
  has no launcher or shortcut, so its window keeps Edge's id. Never change the id: a pinned shortcut keeps the old one.
- **Token.** `GET /launch?code=` spends a one-time code (60 s), sets the cookie `mr_token_<port>` (HttpOnly,
  SameSite=Strict, Path=/) and redirects to `/`. Every `/api/` request and the WebSocket need the cookie, else
  401 `UNAUTHORIZED`; the static UI does not. The token never appears in a URL.
- **Host check.** Every request needs `Host: 127.0.0.1:<port>`, `localhost:<port>` or `[::1]:<port>`, else 403
  `HOST_NOT_ALLOWED` (DNS-rebinding protection).
- **Origin.** A request that can change data (any method but `GET`, `HEAD` and `OPTIONS`, so *Lock now* and the
  import upload too) and the `/api/ws` upgrade must come from the window's own origin (`http://` and the `Host` it
  sent, port included), else 403 `ORIGIN_NOT_ALLOWED`, whether or not it carries the cookie. `SameSite=Strict` does
  not separate ports, so the browser would send the cookie from a page on another port of the same loopback host too.
  `Origin: null` and a missing `Origin` are treated as in server mode (Origin, above); a request without one still
  needs the cookie, as a second launch's does. A refused upgrade, in either mode, carries the status only, not the
  error body.
- **WebSocket `/api/ws`.** Each window holds one; the server pings it every 10 s, and sends `{"type":"alive"}` every
  3 s, by which the window knows the connection is not dead (`AliveMessage`). When the last one closes and none
  reconnects within the grace period (and the first window gets at least 60 s to arrive), the server stops HTTP,
  closes what was registered with `Started.onShutdown` (a `Book` checkpoints its WAL on close), releases the lock
  file and exits with 0. Ctrl+C runs the same shutdown.
- **Window.** Edge in app mode on Windows, Chrome or Chromium in app mode on Linux and macOS, each with its own
  profile under `<data folder>/browser/` (owner-only). There is no default-browser fallback: the token cookie is
  scoped by host, not port, so a profile that visits other sites would send it to other services on loopback. With
  neither browser installed the launch stops with `standalone.failed` (`NO_BROWSER`) and exit code 3. It checks right
  after taking the lock, before the book opens or the lock file is published, so no second launch is ever sent to an
  instance about to stop; a second launch checks before asking for a launch code. Other launch failures exit with 1.
- **A failed launch is shown.** Before it exits, `Main` shows a window (`FailureNotice`) that says what to install
  (`NO_BROWSER`) or where to look (any other reason), and the process ends when it is closed, or on a stop signal.
  Nothing is shown with `--open-window=false` or without a screen, and a window that cannot be shown is logged as
  `standalone.notice_failed`. A start that fails before the launch (bad configuration, no log folder) shows nothing.
- **Window switches.** Every window starts with `--no-first-run`, `--no-default-browser-check`, `--disable-extensions`
  and `--disable-sync`. Without them the Edge profile signed in to the user's Microsoft account, synced their Edge
  extensions, and each extension opened its welcome page in a second, ordinary browser window (issue #245), which
  breaks the rule that the window loads only this app. No switch for turning off Edge's automatic sign-in is added:
  none is documented, so none is claimed; with sync off, a signed-in profile has nothing to install. Not verified on
  a real Windows PC (see the manual check).
- **Password manager off.** When a profile is made, `Default/Preferences` is seeded (owner-only) with
  `credentials_enable_service: false` and `profile.password_manager_enabled: false`, for Edge and Chrome/Chromium, so
  the window never offers to save a Money file's password. No switch is used: `--disable-save-password-bubble` is not
  reliable in current Chromium. The import page's password input also has `autoComplete="new-password"`. Not verified
  on a real Windows PC (see the manual check); if Edge ignored the seeding, the input attribute alone must suffice.
- **Profile reset.** `<data folder>/browser/<edge|chrome>/money-redux-launch-settings` holds the launch-settings
  version. A profile without the current version (made by an earlier launch, so it may hold synced extensions or offer
  to save passwords) is deleted and made again owner-only, with the marker, before the first window opens, once. It
  runs in the launch that starts the server, while it holds the instance lock and before the lock file is published,
  also with `--open-window=false` and also when no browser is installed: the folder depends only on the OS, so a
  browser installed while the server runs finds its profile ready (issue #264). Deletion never follows a symbolic
  link. If it cannot be replaced the launch stops with `standalone.failed` (`PROFILE_RESET_FAILED`, exit code 1); no
  path or message is logged.
- **Unprepared profile.** Every window checks the marker before its browser starts. A second launch, which opens a
  window on a running server, never makes or resets the profile, because a browser may be using it. If the profile
  does not have the current version (the running server is of a build with other settings, or the profile was removed
  while it ran), the launch opens nothing, asks for no launch code, leaves the profile alone and stops with
  `standalone.failed` (`PROFILE_NOT_PREPARED`, exit code 1). Close the app's windows and launch again once the server
  has stopped: that launch starts a server, and makes the profile again.

- **No window (development).** With `--open-window=false` (or `MONEYREDUX_OPEN_WINDOW=false`) a launch that starts the
  server opens no browser and makes no launch code, so no launch URL exists to print or log. Open a window with a
  second launch (without the flag, or with it: a launch that finds a server running and no window always opens one).
  The first-window allowance (60 s) still applies: with no window connected the server stops after it.

### Manual check on Windows and macOS

CI cannot start a real browser. Before a release, with the runnable jar (`java -Xms128m -jar server.jar`) on each machine:

1. Launch. One window opens (Edge on Windows, Chrome on macOS), titled `Money Redux`, and `money-redux.lock` in the
   default data folder (Data folder, above) holds a port.
2. Launch again. On Windows the open window comes forward, also when it was minimised or behind another window, and no
   other opens. Then launch with `--new-window=true` (on macOS, just launch again): a second window opens on the same
   server: one server process, two windows.
3. Close both windows. After the grace period (15 s by default) the server process exits and `money-redux.lock` is empty.
4. On Windows, check the owner-only ACL on the lock file, the `browser/` folder and a launch page (`icacls <path>`
   lists one entry, the owner; under UAC the owner can be the Administrators group, which is accepted).

5. On Windows, with a Microsoft account signed in to Windows and extensions installed in Edge (issue #245): the app
   window opens alone, no extension welcome pages appear, and `edge://extensions` in the app window's profile lists
   none. Also check on a machine that ran an earlier build: the old profile is replaced on the first launch. If that
   build used the old `money-redux` folder, run this check with `--data-dir` pointing at it: a default launch does not
   use the profile there.

6. On Windows (issue #250), in the app window, import a password-protected Money file with its password typed in the
   import page. Record two results separately: no save-password prompt appears (this decides the check), and
   the profile's preferences show the password manager off (whether Edge honoured the seeded preferences; if not, the
   input attribute alone must have stopped the prompt). The app window has no address bar, so read the file instead:
   close every app window, then in PowerShell run
   `(Get-Content "<data folder>\browser\edge\Default\Preferences" -Raw | ConvertFrom-Json) | % { $_.credentials_enable_service; $_.profile.password_manager_enabled }`.
   Both `False` means off. Do not write the password, file name or path down.

7. On Windows 11 with the installed app (issue #541): pin it to the taskbar from the Start menu, and start it from the
   pinned icon. The window shows under that icon, with no second one, and still does a minute later. Click the icon
   with the window minimised, and the Start menu entry with it behind another window: the window comes forward each
   time. Close it and click the icon again within 15 s: a window opens. CI checks the same on a Windows Server runner
   (`.github/scripts/smoke-window.ps1`), except for the pinned icon itself.
8. On Windows with the installed app (issue #617), with a backup of your book made first: in the list of books, choose
   *Open a book file*. The dialog is in front of the app's window, which takes no clicks behind it. Cancel it, and the
   window works again. Make a new book with *Keep it in another folder* on a USB drive, close the app, take the drive out
   and start again: the list shows the book as missing, with its folder. Put the drive back: it opens. Choose a folder
   in OneDrive, and one on a mapped network drive if you have one: the app warns, and lets you go back.

Record only pass or fail and the OS in the table below. Do not paste `icacls` output or paths there, in an issue or in
chat: they show account names.

| Date | OS and browser | Launch, then launch again | Close both | Lock file empty | ACL | No extensions or sync | No save-password prompt | Password manager off | One icon, comes forward |
|---|---|---|---|---|---|---|---|---|---|
| not yet run | Windows 11, Edge | | | | | | | | |
| not yet run | macOS, Chrome | | | | | | | | n/a |

The ACL checks also run in CI on `windows-latest` (`LaunchPageTest`, `InstanceLockTest`, `OwnerOnlyTest`); the owner
there is whatever the runner's account owns files as.

## API errors

Every error response is `{"code": "NOT_FOUND", "params": {}}`: a code from `ErrorCode` and string parameters, never an
English sentence or exception text. Throw `ApiException` from a handler to return one. An unexpected exception is
logged by class name only and returned as `INTERNAL_ERROR` (500).

## Web app version

A tab left open while the server is upgraded keeps running the old web app, and a `PUT` replaces every editable field,
so a save from it would clear each field added since. The web app therefore sends the commit it was built from in
`X-MoneyRedux-Build` with every request, and `WebBuildGuard` checks it on every request that can change data (any
method but `GET`, `HEAD` and `OPTIONS`) before any route runs. A refusal is `WEB_APP_OUTDATED` (409), and nothing is
written.

- **Another commit than the server's** is refused. Reloading the page fixes it. If it does not, the server is serving a
  web UI from an earlier build (an IDE that compiled only the server): build it with Maven.
- **No build id, from a script** (no `Origin` and no `Sec-Fetch-Site`) is accepted. A script that uses a `PUT` must send
  every field that the route has now: a nullable field left out is cleared.
- **No build id, from a browser** (either header is present) is refused: it is a web app from before it sent one.
- **`dev`**, sent by the web app on Vite's dev server, whose code is always current, is accepted.
- *Lock now* (`POST /api/book/lock`) is never refused for this: it sends no data, and must work from any window.
- A build without a git checkout has the commit `unknown`, in the server and the web app alike, so two such builds are
  not told apart, and nor are two builds of one commit with different uncommitted changes.

## Investments

`GET /api/investments` lists every investment account with its holdings, computed on each request from the
investment activities, tax lots, stock splits and latest prices (`InvestmentsHandler`, arithmetic in `Holdings`):

- **Quantity**: adds minus removes, shorts netted in, in today's units: a quantity dated before a split's
  `effective_on` is multiplied by `new_units / old_units`. Splits and prices dated after today are ignored. Void
  activities count nowhere, and nor do lot disposals closed by one.
- **Cost method** (`costMethod`): `LOTS` when the holding has lots and what remains of them is exactly its quantity
  (or the units held long, when a short sale is open too), else `AVERAGE`. Both the cost basis and the realised gain
  come from it.
- **Cost basis** from lots: the remaining part of each lot's cost (`cost_cents`, else the opening activity's total).
  Null when a cost is missing or a short sale is open.
- **Realised gain** from lots: for each disposal closed by a sale, the sale's total pro rata to the quantity, less the
  lot's cost pro rata. Null when a sale's quantity or a sold lot's cost is missing. Disposals by transfer or removal
  give none.
- **Average cost** (`AverageCost`): both figures from the holding's activities, taken one by one in date order. The
  rules are decision D23 in `docs/schema-design.md`. Null, not a guess, where the activities do not say what was paid.
- **Market value**: the exact quantity (before its rounding to 10^-8) x latest price, in the security's currency. A
  price dated before a split is put in today's units (divided by `new_units / old_units`), and the price returned is
  that adjusted one. An account's value adds its own cash and the balances of its linked cash accounts, as Money
  shows it: every non-investment account linked to it, whichever of the two names the other. A
  value-only account (D5) is valued at its balance, which its valuation adjustments set. `GET /api/accounts` gives
  the same value (`valueCents`; one rule and the same reads, `InvestmentValues`) and says which accounts are the
  linked cash of which investment accounts (`linkedCashOf`), so that a list can leave out what a value counts.
- **Last transaction** (`lastTransactionOn`): the latest activity of any kind up to today, void ones left out.
- **Share** (`shareE6`): market value over the total of the whole portfolio, cash counted, as Money's *%Port* is: the
  `totalCents` of `GET /api/portfolio` below. Null for a holding that is not in that total.

Every product of scaled values is exact (`BigInteger`). Rounding is half-up, once for each figure the API returns
for a holding, and once for each part that adds up to one: the cost basis is the sum of each lot's rounded cost
share, and the realised gain the sum, over disposals, of rounded proceeds less rounded cost. By average cost there are
no parts: each of the two is rounded once, however many sales there were. Account totals add the
holdings' figures, so they need no rounding. A figure that does not fit in 64 bits is null rather than an error.

`GET /api/accounts/{uid}/transfer-targets` gives the accounts this one has transferred money to, the one of the latest
transaction first (void ones and money received do not count), for the entry form's Common transfers.

`GET /api/accounts/{uid}/investment-transactions` lists an account's investment activities (`InvestmentTxnsHandler`),
paged and filtered by date as the register is. The register shows only their cash effect on the account itself.

- **Total** (`totalCents`) is unsigned and counts the commission: the activity gives its direction, as the OpenAPI
  description lists. Removed shares and transfers of shares have no total or price: null, unless one other than 0 was
  recorded.
- **Splits**: a transaction dated before a split's `effective_on` has its quantity and price in today's units, each
  rounded once, and `splitAdjusted` true. The total stays as recorded.
- **Other sides**: `transfer` names the other account of a transfer of shares, and `cash` the transaction that holds
  the activity's cash.

Investment transactions are entered with `POST` on that path, and read, changed and deleted with `GET`, `PUT` and `DELETE`
on `/api/investment-transactions/{uid}` (`InvestmentTxnHandler`, `InvestmentTxnStore`). The rules are decision D24 in
`docs/schema-design.md`:

- **Figures**: which ones each activity needs is in D24 and in the operation's description. Quantity, price,
  commission and total must agree (`INVESTMENT_TOTAL_MISMATCH`). Short sales and transfers of shares cannot be written
  (`INVESTMENT_TXN`).
- **Cash**: written, changed and deleted with the transaction, in `cashAccountUid`, else the linked cash account, else the
  investment account itself. Another currency is refused (`INVESTMENT_CASH_CURRENCY`).
- **Tax lots**: `LotStore` keeps them in step, first in first out, for a holding whose lots account for its units. Others stay
  on average cost.
- **Too little held**: a write that leaves less than nothing at the end of a day is refused (`HOLDING_TOO_SMALL`), a purchase
  deleted after its sale included.
- `version`, `uid` and `confirmReconciled` work as for transactions, below; each row of the list has its `version` too. The
  account must be an investment account that is not value-only (`NOT_INVESTMENT_ACCOUNT`).

`GET /api/portfolio` combines the open accounts that are not value-only into one portfolio, for the Home page
(`PortfolioHandler`). It adds up the accounts' figures above, so the two agree:

- **Shares** (`shareE6`) are of the total of what can be valued in the base currency. A security or cash in another
  currency, without a price, or negative (judged after adding the accounts together) is listed with the reason in
  `leftOut`, and is not in the total. Value-only accounts are only counted and valued beside it.
- **Cash** is the accounts' own balances and those of their linked cash accounts, each counted once however many
  accounts it is linked to.
- **Gain** (`gainE6`) is market value less cost basis, over cost basis. It and the average cost are null when the
  cost basis is zero, or unknown in any of the accounts.

`POST /api/securities/{uid}/prices` enters a price (one per day, `source = 'manual'`). `POST
/api/accounts/{uid}/valuations` records a value-only account's value on a day as a `valuation` transaction for the
difference; it is refused (`valueCents`) if a later running balance would no longer fit in 64 bits. Both read the
body strictly: one JSON object, nothing after it, no property twice.

## Transactions

`POST /api/accounts/{uid}/transactions` creates a transaction; `GET`, `PUT` and `DELETE /api/transactions/{uid}`
read, replace and delete one (`TransactionsHandler`, rules in `TxnStore`). Each request is one database transaction:
a refused request writes nothing. Like the other data routes, they are registered only when `ServerApp.create` is
given an open `Book`; `Main` does not open one yet (book selection comes later), so for now they are exercised over
HTTP by the integration tests (`TransactionsApiTest`).

- Bodies must be `application/json` (else `UNSUPPORTED_MEDIA_TYPE`, 415), so a cross-site HTML form cannot post one.
- Every transaction has one or more split lines, and they must sum to its amount (`SPLITS_DO_NOT_SUM`). Amounts must
  be JSON integers, at most 2^53 - 1 either sign; `1.5` or `"150"` is a `BAD_REQUEST`, never rounded. Quantities and
  prices are strings of digits instead (`docs/architecture.md`, Large numbers). Errors name the field
  (`splits[1].categoryUid`), never a value. A `PUT` keeps the lines it names by `uid` and deletes the others.
- The transaction and each line have `classifications`: `{"classificationUid", "valueUid"}`, at most one of each
  classification (`BAD_REQUEST`), and a value only of its own classification (`UNKNOWN_REFERENCE`). A read adds
  `valuePath`, the value's names from the top level down, and gives each level only its own values: a line's value
  counts in place of the transaction's (schema design 3.3). Given, they replace that level's values, so an empty array
  removes them; left out or null, a `PUT` keeps them, so a client that does not know them removes none. They are not
  copied to a transfer's other side. Changing only these moves the version, asks nothing for a reconciled transaction,
  and is an edit made in the app to a re-import: a value added or changed stamps its own row, and one removed, like a
  line removed, stamps the transaction's.
- A line with `transferAccountUid` is one side of a transfer (schema design D1). The server makes the other side, a
  one-line transaction in that account, and keeps it in step: its amount follows, and so do its void flag and, while
  the two dates match, its date (the sides may then have their own dates, as D1 allows). In one currency the other
  amount is the negated amount; `transferAmountCents` may be given only as exactly that. Across currencies the caller
  must give `transferAmountCents`, with the opposite sign to the line (or zero for a zero line); otherwise
  `TRANSFER_AMOUNT`. Removing or retargeting the line deletes the other side; deleting either side of a transfer
  deletes both. A transfer whose other side is one line of a split transaction can change amount from either side,
  but is removed, voided or retargeted only from the split transaction, and its one-line side cannot itself be split
  (`TRANSFER_IN_SPLIT`, 409).
- A loan account's register and statement rows have `paymentCents`, the whole payment of which `amountCents` is the
  principal (`LoanPayments`; the rule is Money's, in the importer's `docs/money-notes.md`). Entered in the loan alone, it
  is the sum of the lines that take something off the loan. Paid from another account, it is the principal and the
  lines there that are not transfers, such as interest and charges; with several transfers to the loan, those lines go
  with the first, and a refund among them is taken off. When more money comes in than goes out (a loan payment taken
  from pay), it is the principal alone. It is null on every other account, and where nothing is paid (an opening
  balance, interest charged, more borrowed) or the payment cannot be told: a transaction with such lines that pays two
  loans, or that is in another currency. One too large for 64 bits is null too, not an error, so that the account's
  other rows and its statements can still be read.
- A register or statement row with several lines has `splitTransfer`, the first of them that moves money to or from
  another account, with that account's name and the line's amount. The web names the transaction by it when it has no
  payee, as it does a bill.
- Concurrency is optimistic. A transaction read carries a `version` (its `revision`, migration V6; register rows
  carry it too), and `PUT` and `DELETE` must send the version read as `?version=` (missing or not a whole number:
  `BAD_REQUEST`). A different version is refused with `STALE` (409) before anything is written, so an editor open in
  one window cannot save old values over a change saved from another. An update that changes anything, its lines
  included, moves on the version of the transaction and of the other side of each of its transfers, so an edit to
  either side makes an editor of the other side stale; an update that changes nothing keeps the version.
- A `reconciled` transaction is changed only once the user confirms it (decision D22). A `PUT` or `DELETE` that would
  change its amount, void or un-void it, delete it, move it to another account, or send another `clearedState` for it is refused with
  `TXN_RECONCILED` (409), whether it is the one named or the other side of one of its transfers. The parameters say what
  to ask: `count` transactions, on the finished statements dated `statementOn` in the accounts `accountUid` (lists
  separated by commas, in one order), and `withoutStatement` of them on none, as those that Money reconciled are. Send
  the request again with `confirmReconciled=<confirm>`, the number given for exactly those transactions on those
  statements: the change and the statements becoming unfinished are one write, and each statement is announced. If they
  are no longer the same, the request is refused again with the new question. Other fields change with no question, and the
  transaction stays reconciled. No `POST` or `PUT` makes one `reconciled`; only finishing a statement does.
- `POST /api/transactions/{uid}/move?version=` with `{"accountUid"}` moves a transaction to another open account. Its uid,
  lines, classifications and every other field stay, except `external_id`, the old account's institution's own id. Both
  sides of a transfer stay paired: the other side only moves its version on. One already in that account is answered as it
  is, whatever the version sent, so a retry after a lost answer is safe. Refused (409): `TXN_MOVE_KIND` (an opening
  balance or a valuation), `INVESTMENT_TXN`, `TXN_MOVE_ACCOUNT` (either account is an investment account or kept by
  valuation), `TXN_MOVE_CLOSED` and `TXN_MOVE_CURRENCY`; and `TRANSFER_SAME_ACCOUNT` (400) when the account is at the
  other side of one of its transfers. A `reconciled` one asks as above, and leaves its statement (decision D22): one
  that a statement in the app reconciled is then `cleared`, and one that Money reconciled stays `reconciled`.
- An amount names the currency it was entered in, so that one begun before its account's currency changed is not saved
  in the new one (decision D21): `currencyCode` on a transaction, a valuation, a statement and a schedule that has an
  account, and `transferCurrencyCode` with a split's `transferAmountCents`. When it is not the account's currency now, the request is
  refused with `ACCOUNT_CURRENCY_CHANGED` (409; `field`, and `currency`, the one it is in now) and nothing is written.
- Whole account numbers are kept only when the book's user has turned that on (`GET` and `PUT
  /api/book/account-numbers`, `keepFull`); a Money import then brings them in, and turning it off removes them. `GET
  /api/accounts/{uid}/number` reveals one, over a connection that is safe for secrets (`SECRET_NEEDS_TLS`).
- Accounts are written with `POST /api/accounts` and `PUT /api/accounts/{uid}?version=` (the `version` on the account
  detail is its `updated_at_ms`, which the `account_updated` trigger moves on every change; a different one is
  `STALE`, 409). A `PUT` replaces every editable field; `kind` and `currencyCode` are sent and cannot change
  (`ACCOUNT_KIND_FIXED`; `ACCOUNT_CURRENCY_LOCKED` on an account from Money, or once a transaction, a statement
  or a schedule refers to the account, which `currencyLocked` on the detail says; decision D21). Closing is setting `closedOn`,
  reopening is clearing it. Every rule of the `account` table is refused with a code and `field` (and `kind`):
  `ACCOUNT_FIELD_NOT_ALLOWED` (card fields on a non-card, a rate on a loan or investment, a related account on a
  non-investment), `ACCOUNT_CLOSED_BEFORE_OPENED`, `ACCOUNT_RELATED_SELF`, `UNKNOWN_REFERENCE`, `CONFLICT` (name).
  Changes are announced as `{"entity":"account",...}`. A re-import still replaces an edited imported account with
  Money's values and counts it in `replaced_app_edits` (D15); the columns Money does not hold stay the app's.
- Securities are written with `POST /api/securities`, `PUT /api/securities/{uid}?version=` and `DELETE
  /api/securities/{uid}?version=`; `GET /api/securities` lists them (hidden and closed included) with their
  `version` (the `updated_at_ms` the `security_updated` trigger moves). A `PUT` replaces every editable field.
  `currencyCode` cannot change once the security has a price or a transaction (`SECURITY_CURRENCY_LOCKED`).
  History refers to securities, so they are hidden or closed with `hidden` and `closed`; `DELETE` works only for one
  with no price, split, transaction or lot (`SECURITY_IN_USE`, 409). `currencyLocked` and `hasHistory` on the
  detail say which. Other refusals: `BAD_REQUEST` (name, kind, dates, lengths), `UNKNOWN_REFERENCE` (currency),
  `STALE`. Changes are announced as `{"entity":"security",...}`.
- A create is made safe to retry by sending the new transaction's `uid` in the body: a lowercase UUIDv7 made by the
  client (else `BAD_REQUEST` on `uid`; the server makes one when none is sent; a `PUT` refuses it). If a transaction
  already has that uid, nothing has changed it since it was made (its version is still 0), and the request would write
  that same transaction (same account, fields and lines, a `newPayeeName` matching the payee the first request made),
  nothing is written and it is returned (201) as the first answer was, so a retry after a lost answer makes no second
  transaction or payee. Any other request with that uid, or one whose transaction has been deleted (its tombstone in
  `deleted_row`), is checked as any create is and then refused with `UID_IN_USE` (409). The transaction row is the
  record of the key, so no table is needed and it survives a restart. The register makes one uid per new entry and
  sends it with every save of that entry.
- Imported rows are edited like any other and keep their Money id; a re-import replaces app edits (D15). Investment
  activities and their cash legs are refused here (`INVESTMENT_TXN`, 409): they are written together, as said above.
- Each line of a transaction read gives its category's `categoryPath` (names from the top level down; empty for none),
  so an editor can show the lines without reading the categories.
- `GET /api/payees/{uid}/last?account={uid}` gives what entry fills in when a payee is picked for a new transaction.
  `source` says where it comes from; `transaction` (copy its lines and amount) or `category` (`uid` and `path`; fill
  only that) is set, never both. The first of these that exists:
  - `this_account`: the payee's latest transaction in that account (latest date, then latest entered; standard, not
    void, no investment cash).
  - `other_account`: its latest usable one in another account. One with a transfer is not usable, as its accounts say
    nothing about this one. An account in the same currency gives the `transaction`; one in another currency gives only
    the `category`, from a transaction with a single, categorised line, because its amounts do not apply.
  - `default_category`: the payee's default category.
  - `none`: nothing to fill; both are null.

- `POST /api/classifications/{uid}/values` with `{"name": ..., "parentUid": ...}` creates a value from entry; the
  parent is optional and must be a value of that classification. A name already used under the same parent, ignoring
  case, is `CONFLICT`.

### Reconciling against a statement

The rules are schema design D22; `StatementsHandler` has the routes and `StatementStore` the rules. Each request is one
database transaction. Every write to a started statement sends `?version=`. Each change is announced as
`{"entity":"statement",...}`; it can also have changed the account's register.

| Request | Does |
|---|---|
| `GET /api/accounts/{uid}/statements` | The account's statements, unfinished ones too, latest date first; `reconciledBalanceCents` is the opening balance to offer for the next; `unfinishedUid` is the unfinished one to open, the earliest when there are several |
| `POST /api/accounts/{uid}/statements` | Starts one: enters its fees and interest, and ticks what is already `cleared` up to its date |
| `GET /api/statements/{uid}` | Details, figures, and the transactions to tick with their running balance |
| `PUT /api/statements/{uid}` | Replaces the details; `fee` or `interest` left out is deleted |
| `DELETE /api/statements/{uid}` | Discards an unfinished one, or undoes the account's latest finished one |
| `POST .../ticks` | `{"tick": [...], "untick": [...]}`, transaction uids; answers with the figures and those transactions only |
| `POST .../auto-balance` | Works out which transactions are on the statement and ticks them when there is one answer; never finishes it |
| `POST .../adjustment` | `{"categoryUid": ...}`: makes the one adjustment the whole difference, or deletes it when none is needed. `BAD_REQUEST` (`amountCents`) when that is past 2^53 - 1 |
| `POST .../finish` | Makes the ticked transactions `reconciled`; refused unless the difference is zero |

- Every amount has the ledger's sign, as in the register: what is owed on a card, and a fee, are negative. The web turns
  them into what a statement prints.
- Starting is refused for an investment or value-only account (`ACCOUNT_NOT_RECONCILABLE`), while the account has an
  unfinished statement (`STATEMENT_UNFINISHED`, so a repeated start enters nothing twice), and for a date it has a
  statement for (`CONFLICT` on `statementOn`).
- The statement's version is a digest, as a schedule's is, of its row, the transactions ticked for it and those it
  entered. So a change made to one of them in the register makes an open statement screen `STALE`; adding a transaction
  does not.
- Other refusals (409): `STATEMENT_FINISHED`, `STATEMENT_NOT_BALANCED`, `STATEMENT_NOT_LATEST`,
  `STATEMENT_TXN_NOT_LISTED` (ticking one that is void, reconciled or another statement's) and `STATEMENT_ENTRY_LOCKED`
  (the fee, interest or adjustment has been split, made a transfer or ticked for another statement: change it in the
  register). Deleting a statement deletes what it entered as the register would, so it can be refused with
  `TRANSFER_IN_SPLIT`.
- Auto-balance (`AutoBalance`) answers `ticked`, `choose` or `none`, with the transactions each answer leaves out and the
  statement as it is then. Only `ticked` changes anything, and it replaces the ticks made before. At most 10 answers are
  given, and the search for sets of three stops after 5 million pairs, about 3,000 transactions in the last 7 days.
  `complete` is false when either cut the search short; a single answer is then offered, not ticked.
- Changing a transaction of a finished statement makes it unfinished, once confirmed (`TXN_RECONCILED`, under
  Transactions). `DELETE` takes `confirmReconciled` too: a fee, interest or adjustment that has been made a transfer goes
  with its other side, which can be reconciled in another account. It never asks about the statement's own transactions.
- A re-import of the Money file (schema design D15) removes the statements of accounts from Money and gives their
  transactions Money's cleared state again. A finished statement of an account made in the app that loses a transfer, and
  no longer balances, becomes unfinished.

### Editing and merging payees and categories

`GET /api/payees/{uid}` and `GET /api/categories/{uid}` give a row with its `version`, which `PUT` and `POST
.../merge` send back as `?version=` (a different one is `STALE`). Rules: `PayeeStore` and `CategoryStore`.

- `PUT /api/payees/{uid}` replaces the name, hidden flag, default category, notes and aliases. An alias
  (`matchType`, `pattern`) belongs to one payee (`CONFLICT`); a `regex` one must compile.
- `PUT /api/categories/{uid}` renames, hides or unhides. It does not move a category to another parent.
- `POST .../merge` with `{"intoUid": ...}` moves everything that names the row to the other and deletes it. A
  merged payee's aliases go to the other, which keeps its own values and takes a default category or notes it lacks.
  Categories must be of one kind (`MERGE_KIND_MISMATCH`); subcategories move too, and must still fit in three
  levels (`MERGE_TOO_DEEP`) with names the other does not already use (`CONFLICT`).
- A re-import of the Money file (schema design D15) still treats Money as the truth for imported rows: it brings
  back a merged-away one with its transactions, undoes a rename, and drops an alias added to an imported payee.

## Schedules

`POST /api/schedules` creates a scheduled bill, deposit or transfer; `GET`, `PUT` and `DELETE /api/schedules/{uid}`
read, replace and delete one; `POST /api/schedules/{uid}/end` ends one; `PUT` and `DELETE
/api/schedules/{uid}/exceptions/{occurrenceOn}` change one occurrence and undo that (`SchedulesHandler`, rules in
`ScheduleWriter`, shape in `ScheduleInputParser`). Each request is one database transaction: a refused request writes
nothing. `GET /api/bills`, entering and skipping bills, and the forecast read the result (`ScheduleStore`).

- Every rule of schema design 3.6 is checked and refused with a code: the enums, `estimateCount` exactly for
  `average`, `intervalCount >= 1`, month days 1 to 31 or -1 (`monthDay` only on monthly, semi-monthly and yearly
  rules, `monthDay2` only on semi-monthly ones and not the same day), `maxOccurrences >= 1`, one or more lines that
  sum to the amount (`SPLITS_DO_NOT_SUM`), not both a category and a transfer on a line, no transfer to the
  schedule's own account (`TRANSFER_SAME_ACCOUNT`). A schedule as sent must have an occurrence to come
  (`SCHEDULE_NO_OCCURRENCE`); no other order is enforced between its dates, as Money lets users move the next date.
- `card_spending` and `loan` amounts are worked out from other data (Money's planner spending, the loan's terms), so
  a schedule keeps them only as imported: it may switch from them to `fixed` or `average`, never to them
  (`SCHEDULE_METHOD_NOT_ALLOWED`), and `loan` needs its principal line. A `PUT` keeps the lines it names by `uid`;
  a kept line keeps its loan part while its category and transfer account are unchanged.
- A bill that pays a credit card may pay another amount than its own (schema design D20): the statement balance, on a
  card with that rule, or what is left of the minimum on the card's latest finished statement, for the first payment
  after it. The bills list, the forecast and entering the bill give the same amount; the schedule's detail keeps its own.
- The next due date: on create, `nextDueOn` or the rule's first date on or after `startOn`. On a `PUT`, `nextDueOn`
  when given; otherwise the stored date while the rule (frequency, interval, days, start) is unchanged, and the new
  rule's first date on or after the stored one when it changes (`Recurrence.firstOnOrAfter`). Exceptions on or after
  the next date that the new rule no longer gives are deleted.
- Ending sets `is_active` 0 and clears `next_due_on`, keeping the schedule, its lines and its history; an ended
  schedule is not changed any more (`SCHEDULE_ENDED`). Delete is refused once a transaction was entered from the
  schedule (`SCHEDULE_HAS_ENTRIES`): end it instead.
- An exception skips one coming rule date (`NOT_AN_OCCURRENCE` for any other date), or moves it, changes its amount,
  or both. A new amount must fit the lines: one line, or a loan payment whose principal takes the difference
  (`SPLITS_DO_NOT_SUM` on `amountCents` otherwise), so the occurrence can still be entered.
  Only a coming occurrence's change can be undone: for a date before the next due date, or one already entered, the
  `DELETE` is refused (`SCHEDULE_OCCURRENCE_PASSED`, 409) and writes nothing. Next due is not moved back.
- Concurrency is optimistic, as for transactions: every write to an existing schedule sends `?version=` from the
  detail read, and a different version is refused with `STALE` (409). The version is a digest of the schedule's row,
  lines and exceptions (53 bits, so a JavaScript number holds it), so it moves on any change by any writer, entering
  or skipping a bill included, with no column of its own; a write that changes nothing keeps it.
- A bill is entered or skipped only as the user reviewed it (issues #130 and #332): each bill in `GET /api/bills` has a `version`, a
  digest of what entering it would write (dates, account, payee, number, memo, amount and lines), and `POST
  /api/bills/{uid}/enter` and `/skip` send it back. When a re-import, an edit or another transaction has changed any of that
  since, the bill is refused with `BILL_CHANGED` (409), nothing is written, and the web app reads the list again.
- A bill with `autoEnter` is entered by the server once it is due, or `autoEnterDays` (0 to 31) days before (`AutoEnter`,
  issues #604 and #605), every missed occurrence included, each dated its due date, also when it is entered early, and
  written as `/enter` writes it. This runs ahead of the first book request after
  the book opens, after an import, on a new day (the server's date) and after a change to a schedule or an account, so
  no answer shows a bill as overdue that could be entered; it waits while an import runs. A bill with no account, one
  that uses a closed account and one that `/enter` would refuse stay listed as overdue. As with `/enter`, only the next
  occurrence by the rule can be entered, so one moved past the next holds that back until its new date. A bill
  that pays a card's statement balance waits until the statement has closed, however many days early it asks for. The days
  early come from Money; a book imported before they were kept has 0 until the Money file is imported again.
- Each change is sent to every window on `/api/ws` while the book is open: `{"type":"change","entity":"schedule",
  "uid":"...","action":"created"|"updated"|"deleted"}` (`ChangeMessage`), also after a bill is entered or skipped. It
  names the row only.
- Messages are not replayed, so each window is also told a number that counts the changes to the book's data:
  `{"type":"changeNumber","number":n,"day":"YYYY-MM-DD"}` (`ChangeNumberMessage`), as it connects, when the book
  opens and after each change. Every request that can change data counts, as do a finished import and an automatically entered bill. A
  window that reconnects reads its data again only if the number, or the server's day, differs from what it was when
  the window last read everything. The
  number starts at the time the server first served the book, so it is higher after a restart.

## Web UI

Files under `/web` on the classpath are served, and any other non-API path returns `/web/index.html` (the
single-page app's routes). The Maven build runs the `web/` build and copies `web/dist` there (see `web/README.md`; Node is
needed, or use `-Dweb.skip=true`). Without it the server logs `web_ui.missing`
and serves only the API.

## Timing the password key

D18.2 sets the bar for unlocking a book: the password key's Argon2id derivation (64 MiB, 3 passes, 4 lanes) should
take about 1 s or less, and the parameters are lowered if a modest PC is slower. To time it on a machine, with
Java 25, build the jar from the repository root (`mvn -B -DskipTests -Dweb.skip=true package -pl server -am`) and run:

```
java -cp server/target/money-redux.jar io.github.seud0nym.moneyredux.server.book.Argon2Timing [runs]
```

With a jar downloaded from a release, give its path after `-cp` instead.

It derives `runs` keys (default 5, at most 50) from random passwords and logs one line each, then a result:
`cold_ms` is the first derivation in the fresh JVM, which is what a person waits for at unlock; `warm_ms` is the
median of the rest; `timing_verdict` is `UNDER_ONE_SECOND` or `OVER_ONE_SECOND`, judged on `cold_ms`. The first line
gives the parameters and what the JVM sees (`cores`, `heap_mib`). Only numbers are logged. Exit status: 0 when
timed, 1 if a derivation failed (for example `OutOfMemoryError` on a small heap), 2 for a bad argument. Run it two
or three times and take the typical `cold_ms`; record the machine and the result in D18.2.

## The book file

`Book.create(path, log)` makes a new SQLite file and migrates it; `Book.open(path, log)` opens an existing one and
brings it up to date (it never creates a file, and refuses one that is not a book without touching it);
`close()` ends it. Queries go through `book.dsl()` (jOOQ). Failures are a `BookException` with a reason
(`NOT_FOUND`, `ALREADY_EXISTS`, `NOT_A_BOOK`, `OPEN_FAILED`, `MIGRATION_FAILED`), never a message or a path.

- Every connection, Flyway's too, comes from `ConnectionFactory`, the only class that uses `org.sqlite`: WAL,
  `foreign_keys = ON`, a 5 s busy timeout. File encryption (D12) later changes that class alone.
- Migrations are `src/main/resources/db/migration/V<n>__<name>.sql`, append-only. `V1__core.sql` is the book,
  accounts, payees, categories, classifications, transactions and statements (`docs/schema-design.md` 3.1 to 3.4).
  It replaced the foundation's placeholder V1, so books made before it cannot be opened: make them again.
- jOOQ classes (`...server.db`) are generated at build time into `target/generated-sources/jooq`: the migrations are
  applied to a scratch file in `target/codegen`, which jOOQ reads. Never committed, never edited. Every SQLite
  `INTEGER` is generated as `Long` (cents and epoch milliseconds overflow `Integer`). jOOQ reads each table's SQL to
  find its keys, so `CHECK`s use only what its parser knows: no `GLOB` or `printf`, and `COLLATE` straight after the
  type. Its open-source parser cannot read `CREATE TRIGGER`; the `Cannot parse SQL` lines it logs for triggers at
  INFO are expected.
- New rows get their `uid` from `Uid.next()` (UUIDv7). The one exception is a new transaction whose `uid` the client
  sent (idempotent create, above), which must pass `Uid.isValid` first. Ordinary inserts and updates leave
  `created_at_ms` and `updated_at_ms` to the triggers. Sync and restore, which must keep a row's saved times, supply
  both on insert and `updated_at_ms` on update; the triggers then keep them. `deleted_row` is written only by
  triggers. Never use `INSERT OR REPLACE` (or `REPLACE`) on a user-data table: SQLite's implicit delete does not fire
  the delete trigger, so the replaced row would leave no tombstone. Use an upsert (`ON CONFLICT ... DO UPDATE`), which
  keeps the `uid`.
- `Seed` loads the starter data a new book gets (`docs/schema-design.md` section 7) from `src/main/resources/seed/`:
  `currencies`, `accountGroups(locale)` and `categories(locale)`. Localised files are under `seed/<locale>/`, with
  fallback to the language and then `en`.
- `BookSetup.create(dsl, name, baseCurrencyCode, locale)` fills a book just made by `Book.create`, in one transaction:
  the `book` row (`id = 1`, new `uid`, `budget_start_month` 1), all currencies with the base one enabled (it must
  exist and not be historic), then the account groups with each kind's default (`account_kind_default`, which new
  accounts read: D16), budget groups and categories. It returns nothing and makes no user. Refusals are
  `BookException` reasons `INVALID_NAME`, `INVALID_BASE_CURRENCY`, `ALREADY_SET_UP` and `SETUP_FAILED` (a wrapped database error); any failure leaves the book
  empty. The Money import loads currencies and account groups through `Seed` itself and does not call it.
- `Users.ensure(dsl, subject, displayName, locale)` makes a user and its `user_setting` row if either is missing, in
  one transaction, and returns the user's id; it never changes existing rows (D17), and a user that already has its
  settings is only read, so opening a ready book takes no write lock. Settings defaults come from the
  locale: first day of week from CLDR, financial year 1 July for AU, 1 April for NZ, 6 April for GB, else 1 January.
  `BookStarter` calls it for `Users.LOCAL` with the machine's locale every time it opens the book.
  `Users.ensureSignedIn` does the same for someone signed in to a server, starting from the `local` user's settings and forecast accounts. A database error is `BookException` reason `USER_SETUP_FAILED`, and nothing is kept.
- The JDBC driver is `sqlite-jdbc-crypt` (`io.github.willena:sqlite-jdbc`), a fork of xerial's with the same API that
  also writes the SQLCipher 4 format (`docs/schema-design.md` D18.1). `Book.create(file, dataKey, log)` and
  `Book.open(file, dataKey, log)` take an optional 32-byte data key: with one, the book is encrypted (raw key,
  `cipher=sqlcipher`, `legacy=4`), set only in `ConnectionFactory` through the driver's config, never in the URL or
  through jOOQ, and zeroed when the book closes. A wrong key is `OPEN_FAILED`, carrying the SQLite result code only.
  Every book connection, Flyway's included, sets `temp_store = MEMORY`.
- `mvn verify -pl server -am -Psqlite-xerial` builds and tests on xerial's driver, the fallback. CI runs it as a
  separate job that may fail without blocking. There, encrypted books refuse to open, a Money import fails (its files
  are always encrypted), and the tests of both are skipped.
- `server/perf/run.sh [runs]` runs the performance check of D18.11 on a large synthetic book (xerial plain, crypt
  plain, crypt SQLCipher, with and without a 64 MiB page cache), a fresh JVM per measurement; results go to
  `server/target/perf/`.

## Money import

`MnyImport.run(book, stagingFile, log)` imports the Money importer's staging file
(`importer/mny/docs/staging-schema.md`, version 8) into a book that has its `book` row and no ledger yet (no accounts, categories, payees, institutions,
classifications or transactions, so before any starter categories are seeded):
the core ledger of `docs/schema-design.md` 6.1, then the 6.2 checks, all in one transaction. It returns the
`import_run` id and every `ImportCount`; a failure is an `ImportException` with a reason, and the book is unchanged.
Each import records the Money file's identity (`book.mny_identity` and `book.mny_file_identity`, staging's
`meta.source_identity` and `meta.source_file_id`).

Into a book that already has a Money import, the same call re-imports (`Reimport`, design D15): the staging file is
imported in full into a book in memory, with every check of a first import, then the book is brought to match it in
one transaction, by table and Money id. The result also holds, per table, the rows inserted, updated, deleted and
hidden, and the app edits replaced (`SyncAction`); `import_run.counts_json` stores them. A staging file from another
Money file is refused (`DIFFERENT_FILE`). The file is known by its salt (`book.mny_identity`) or, when Money
has replaced that, by Money's own id for it (`book.mny_file_identity`). A book that recorded no such id refuses a file
that has one but another salt, as does a book that recorded no salt either (`BOOK_IDENTITY_MISSING`), unless the caller
passes `ownFileConfirmed` (the user confirms the staging file is from the book's own Money file): the result's
`identityAdopted` and `counts_json`'s `identity_adopted` then say so. Any other file is refused (`DIFFERENT_FILE`).
Without the same salt, at least half of the book's transactions from Money must be in the file too (design D15).
A change in Money that would change a row made in the app
stops the re-import (`APP_ROW_CONFLICT`). What was made in the app in an account from Money (transactions, valuations,
schedules, statements) is removed (`AppEntries`; `APP_REMOVED` in the counts), as are the prices the app holds for Money's
securities, and payees, categories and classification values made in the app that nothing uses. The caller must confirm how many rows (`Confirmed.removals`): otherwise the re-import is undone and
refused (`APP_ENTRIES_NOT_CONFIRMED`), and `ImportException.removal()` (`removal` in the API's import status) has the
number, the count per table, how many finished statements of accounts made in the app would be unfinished again
(`MADE_UNFINISHED` in the counts) and the names of the accounts made only in the app. `POST /api/import` takes the
number as `confirmRemovals`. The copy is held in memory only (SQLite temporary storage too), never in a file.
Every import status says which run it is of (`runNumber`): each run has a higher number than any before it, also after a
restart or an unlock, so that a window can ignore one of an older run that arrives late.
The last run's outcome (`DONE` or `FAILED`, with its `runNumber`) is still reported after the book is locked and
unlocked. It is held in memory, without the names of accounts, which are read from the book again, and is gone after
a restart or once a restore replaces the book.

- The importer runs in-process (`MnyExtractor`) and writes no private report. Its raw archive and staging are encrypted
  with a random key made for each run, whatever the book's state, held only in memory and zeroed when the run ends
  (`Extraction`; design D18.7), because deleting them alone leaves readable bytes on the disk. On xerial's driver,
  which cannot encrypt, an import of a Money file fails (`EXTRACT_FAILED`) and writes nothing.
- The staging file is opened read-only (`ReadOnlyFile`) and never written. Its rows are read with a few fixed
  plain-SQL queries: the staging schema has no generated jOOQ classes.
- Each new account is filed under its kind's `account_kind_default` group (design D16); a kind with none leaves the
  account with no group, counted (`ACCOUNT_WITHOUT_GROUP`). A re-import copies the defaults into its book in memory
  with the groups.
- Logs: `import.started`, one `import.counted` per count, on a re-import one `import.synced` per table and action
  that is not zero and `import.identity_adopted` when the identity was adopted (never the identity itself),
  `import.done`; on failure `import.failed` with the reason
  and, where one row is at fault, its Money id; a failed check also logs `import.check_failed` with the check's name
  and a count. Never a name, memo, amount, date or path.
- Tests build synthetic staging files from the importer's `/schema/*.sql` (a test-scoped dependency) and stage the
  synthetic `sample.mny` end to end.
