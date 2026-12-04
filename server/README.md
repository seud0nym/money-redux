# server

The app server: Java 25, Javalin, jOOQ, Flyway, SQLite. Serves the JSON API, its OpenAPI description, the WebSocket
used for change notifications and standalone shutdown, and the built web UI.

Not started. Created by the foundation work; it joins the module list in the root `pom.xml` then.

Planned layout:

```
server/
  pom.xml
  src/main/java/io/github/seud0nym/moneyredux/server/...
  src/main/resources/db/migration/V1__....sql     Flyway migrations: append-only once on main
  src/test/java/...
```
