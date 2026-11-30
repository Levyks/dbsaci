---
title: Getting started
description: Run dbSaci in front of PostgreSQL or MariaDB and connect an Oracle client to it.
---

dbSaci needs either PostgreSQL with the [`orafce`](https://github.com/orafce/orafce)
extension available, or MariaDB 11.8+ (any `lower_case_table_names`; dbSaci
sets `SQL_MODE=ORACLE` and the rest of the session itself), plus a login role
for the proxy to use. Below, "the client" is any supported Oracle driver.

:::note[Getting the image / binary]
`docker pull levyks/dbsaci:0.3.5` — a ~20 MB image: one static binary (musl + mimalloc) and a CA bundle on `scratch`; no shell, no package manager.
Every release is published on [Docker Hub](https://hub.docker.com/r/levyks/dbsaci/tags)
as `levyks/dbsaci:<version>` (matching the git tag `v<version>`), and `latest`
follows the newest release; pin a version in anything you deploy. The image is
also buildable from the repo's
[`Dockerfile`](https://github.com/Levyks/dbsaci/blob/main/Dockerfile).
Stand-alone binaries are attached to each
[GitHub release](https://github.com/Levyks/dbsaci/releases/latest), and
[building from source](#option-e--build-from-source) is a single `cargo build`.
:::

## Option A — Docker Compose (proxy + database)

The fastest way to try it. This brings up PostgreSQL 18 with `orafce` and dbSaci
in front of it.

Build the PostgreSQL + `orafce` image once (or point `image:` at any PostgreSQL
image where `CREATE EXTENSION orafce` works):

```bash
docker build -t dbsaci-postgres:18 \
  https://github.com/Levyks/dbsaci.git#main:testcontainers --build-arg PG_VERSION=18
```

```yaml title="docker-compose.yml"
services:
  postgres:
    image: dbsaci-postgres:18
    environment:
      POSTGRES_PASSWORD: pgpw
      POSTGRES_DB: appdb
    ports: ["5432:5432"]

  dbsaci:
    image: levyks/dbsaci:0.3.5
    depends_on: [postgres]
    environment:
      DBSACI_LISTEN: 0.0.0.0:1521
      DBSACI_DB_HOST: postgres
      DBSACI_DB_PORT: "5432"
      DBSACI_DB_NAME: appdb
      DBSACI_DB_PASSWORD: pgpw
      DBSACI_ORACLE_VERSION: "19"     # or "11"
      DBSACI_HEALTH_ADDR: 0.0.0.0:9500
    ports:
      - "1521:1521"   # Oracle listener
      - "9500:9500"   # /healthz /readyz /metrics
```

```bash
docker compose up -d
```

Then point any Oracle client at `//localhost:1521/FREEPDB1`, logging in with the
PostgreSQL role and password (here `postgres` / `pgpw` — see
[Credentials](#credentials-multi-user)).

## Option B — `docker run` against your own PostgreSQL

```bash
docker run --rm -p 1521:1521 -p 9500:9500 \
  -e DBSACI_LISTEN=0.0.0.0:1521 \
  -e DBSACI_DB_HOST=host.docker.internal \
  -e DBSACI_DB_PORT=5432 \
  -e DBSACI_DB_NAME=appdb \
  -e DBSACI_DB_PASSWORD=pgpw \
  -e DBSACI_ORACLE_VERSION=19 \
  -e DBSACI_HEALTH_ADDR=0.0.0.0:9500 \
  levyks/dbsaci:0.3.5
```

Your PostgreSQL must have `orafce` installed in the target database
(`CREATE EXTENSION IF NOT EXISTS orafce;`).

## Option C — MariaDB backend

MariaDB 11.8+ supplies an Oracle compatibility mode. dbSaci enables it on each
backend session (no server `sql-mode` or `lower-case-table-names` setting
needed), applies Oracle's identifier rules itself (see
[Identifier case](#identifier-case)), and adds rewrites for the Oracle
constructs MariaDB does not implement itself.

An Oracle user `APPUSER` is the MariaDB account `appuser` and works in the
database `APPUSER` — Oracle's schema == user. The port defaults to `3306` and
there is no default database (`--db-name` is only a fallback for logins without
one of their own):

```bash
docker run -d --name dbsaci-mariadb -e MARIADB_ROOT_PASSWORD=root \
  -e MARIADB_DATABASE=APPUSER -e MARIADB_USER=appuser -e MARIADB_PASSWORD=apppw \
  -p 3306:3306 mariadb:11.8

# once per server (and after upgrading dbSaci): the Oracle data dictionary
dbsaci --backend mariadb --db-host 127.0.0.1 install --admin-password root

# is everything in place for this login?
dbsaci --backend mariadb --db-host 127.0.0.1 --db-user appuser:apppw check --user appuser

# load an existing Oracle schema script (SQL*Plus style); without --apply it
# only prints the translation and what it could not translate
dbsaci --backend mariadb --db-host 127.0.0.1 --db-user appuser:apppw \
  migrate schema.sql --apply --user appuser

# run the proxy (serve is the default subcommand)
dbsaci --backend mariadb --db-host 127.0.0.1 --db-user appuser:apppw
```

The same options work as `DBSACI_*` variables (`DBSACI_BACKEND=mariadb`, …), so
the container image runs the same way. On startup, `serve` checks every
configured login and logs what it found. A login allowed to create the
dictionary installs or upgrades it there; a dictionary that stays missing or
stale is fatal at startup — run the one-shot `install` below (or, only for a
deliberate degraded deployment, opt out with `--allow-stale-dictionary` /
`DBSACI_ALLOW_STALE_DICTIONARY=true`).

With Docker Compose, a one-shot `install` service creates (or, after an upgrade,
updates) the dictionary before the proxy starts:

```yaml title="docker-compose.yml"
services:
  mariadb:
    image: mariadb:11.8
    environment:
      MARIADB_ROOT_PASSWORD: root
      MARIADB_DATABASE: APPUSER
      MARIADB_USER: appuser
      MARIADB_PASSWORD: apppw
    healthcheck:
      test: ["CMD", "healthcheck.sh", "--connect", "--innodb_initialized"]
      interval: 5s
      retries: 30

  # Creates or upgrades the Oracle data dictionary, then exits.
  dbsaci-install:
    image: levyks/dbsaci:0.3.5
    command: install
    depends_on:
      mariadb: { condition: service_healthy }
    environment:
      DBSACI_BACKEND: mariadb
      DBSACI_DB_HOST: mariadb
      DBSACI_ADMIN_PASSWORD: root

  dbsaci:
    image: levyks/dbsaci:0.3.5
    depends_on:
      dbsaci-install: { condition: service_completed_successfully }
    environment:
      DBSACI_BACKEND: mariadb
      DBSACI_DB_HOST: mariadb
      DBSACI_DB_USERS: appuser:apppw
      DBSACI_LISTEN: 0.0.0.0:1521
      DBSACI_HEALTH_ADDR: 0.0.0.0:9500
    ports:
      - "1521:1521"   # Oracle listener
      - "9500:9500"   # /healthz /readyz /metrics
```

Then connect as `appuser` / `apppw` to `//localhost:1521/FREEPDB1`.


## Option D — Binary from GitHub Releases

Each [GitHub release](https://github.com/Levyks/dbsaci/releases/latest) carries
a static Linux x86_64 binary (`x86_64-unknown-linux-musl`, any distribution), a
Windows x86_64 build, and `SHA256SUMS`. On other platforms,
[build from source](#option-e--build-from-source). Extract the archive and run:

```bash
./dbsaci \
  --listen 0.0.0.0:1521 \
  --db-host 127.0.0.1 --db-port 5432 \
  --db-name appdb --db-password pgpw \
  --oracle-version 19 \
  --health-addr 127.0.0.1:9500
```

Every option has both a CLI flag and a `DBSACI_*` environment variable; the flag
wins. Run `dbsaci --help` for the full list. See [Configuration](/dbsaci/configuration/).

## Option E — Build from source

```bash
git clone https://github.com/Levyks/dbsaci
cd dbsaci

# a PostgreSQL + orafce image for local use
docker build -t dbsaci-test-pg:18 testcontainers
docker run -d -e POSTGRES_PASSWORD=postgres -P dbsaci-test-pg:18

DBSACI_LISTEN=0.0.0.0:1521 \
DBSACI_DB_HOST=127.0.0.1 DBSACI_DB_PORT=<mapped-port> \
DBSACI_DB_NAME=postgres DBSACI_DB_PASSWORD=postgres \
cargo run --release --bin dbsaci
```

Requires a stable Rust toolchain (2024 edition).

## Connecting a client

The service name in the connect string is cosmetic — use `FREEPDB1` (or
`XEPDB1`, or anything). The host/port are dbSaci's listener.

```python title="python-oracledb (thin)"
import oracledb
conn = oracledb.connect(user="appuser", password="apppw",
                        dsn="localhost:1521/FREEPDB1")
print(conn.cursor().execute("SELECT 'hello' FROM dual").fetchone())
```

```java title="Oracle JDBC thin"
var ds = new oracle.jdbc.pool.OracleDataSource();
ds.setURL("jdbc:oracle:thin:@//localhost:1521/FREEPDB1");
ds.setUser("appuser");
ds.setPassword("apppw");
try (var c = ds.getConnection();
     var rs = c.createStatement().executeQuery("SELECT sysdate FROM dual")) {
    rs.next();
    System.out.println(rs.getTimestamp(1));
}
```

```csharp title="ODP.NET managed"
using Oracle.ManagedDataAccess.Client;
using var c = new OracleConnection(
    "User Id=appuser;Password=apppw;Data Source=localhost:1521/FREEPDB1");
c.Open();
using var cmd = new OracleCommand("SELECT 1 FROM dual", c);
Console.WriteLine(cmd.ExecuteScalar());
```

## Credentials (multi-user)

An Oracle login is a challenge/response — the password never crosses the wire —
so dbSaci must already hold each user's backend password. Declare them up
front, and an Oracle client then authenticates with the **same** user/password it
would use against the backend directly:

```bash
dbsaci \
  --db-user alice:s3cret --db-user bob:hunter2 \   # repeatable, CLI only
  --db-users-file /etc/dbsaci/users              \ # file of user:password lines
  --db-password postgres                           # fallback for anyone not listed
```

Environment equivalents: `DBSACI_DB_USERS="alice:s3cret,bob:hunter2"`,
`DBSACI_DB_USERS_FILE=...`, `DBSACI_DB_PASSWORD=...`.

Sources layer **file &lt; `DBSACI_DB_USERS` &lt; `--db-user`**. The username is
matched case-insensitively; a user with no match and no fallback is rejected with
`ORA-01017`. The matched password drives both the login challenge and the backend
connection.

## Schemas

dbSaci follows Oracle's **schema == user** model. On **PostgreSQL**, on connect
it ensures a schema named after the user exists (`CREATE SCHEMA IF NOT EXISTS
"<user>"`) and sets `search_path` to `"<user>", oracle, public`:

- unqualified `CREATE TABLE` / `SELECT` resolve in the user's own schema first;
- other users' schemas are reached by qualifying (`SELECT * FROM hr.employees`,
  with the usual `GRANT USAGE ON SCHEMA` / `GRANT SELECT`), exactly as in
  Oracle;
- `ALTER SESSION SET CURRENT_SCHEMA = hr` redirects unqualified resolution;
- **`public`** is the shared fallback — objects there resolve unqualified for
  every user, and are always reachable explicitly as `public.<name>`. Point
  dbSaci at an existing PostgreSQL database whose tables live in `public` and
  they work unchanged.

If the backend role lacks `CREATE` on the database the connection still
succeeds; objects then resolve via `oracle` / `public` and a warning is logged.

On **MariaDB** a database *is* the schema and `USE` selects exactly one (there is
no `search_path`). The Oracle login `APPUSER` connects as the MariaDB account
`appuser` and starts in the database named after the login — the Oracle name,
`APPUSER` (stored per [Identifier case](#identifier-case)) — otherwise in
`--db-name`. Other schemas are reached by qualifying (`SELECT * FROM hr.emp`,
with grants) or `ALTER SESSION SET CURRENT_SCHEMA = hr`.

## Provisioning (read-only / least-privilege roles)

### PostgreSQL

dbSaci installs a set of **global** objects once: the `dbsaci` and `sys`
schemas, the `SYS.*` catalog views, and `public.*` / `dbms_*` helper functions.
Creating them needs `CREATE` on the database and on `public` — more than a
read-only integration role has.

It is a one-time install, not per-session. When those objects are already
present at the running version, **every login role skips the install entirely
and just uses them** — and the installing connection grants read / execute on
them to `PUBLIC`, so an unprivileged role needs no per-role grants.

So for a least-privilege setup: make **one** connection with a role that can
create them (any superuser, or a role with `CREATE` on the database + `public`),
then point your read-only roles at dbSaci. If the objects are missing and the
connecting role cannot create them, dbSaci logs one actionable line and the
session still serves plain queries (`orafce` functions included) — only the
`SYS.*` catalog and a few helpers are unavailable until an admin provisions.

### MariaDB

The data dictionary — `ALL_*` / `USER_*` / `SYS.*` views, `V$VERSION`,
`NLS_SESSION_PARAMETERS`, `SYS_CONTEXT`, `DBMS_OUTPUT`,
`DBMS_METADATA.GET_DDL` and a few Oracle functions MariaDB lacks — lives in one
database, `dbsaci_sys`, installed **once per server and dbSaci version**:

```bash
dbsaci --backend mariadb --db-host db.internal install \
  --admin-user root --admin-password '<admin-password>'
```

It is also installed automatically on first connect when the login may create
it. The views run with the caller's rights and are granted to `PUBLIC`, so
`ALL_TABLES` shows exactly what that account can see and an unprivileged login
needs no per-account grants. **Nothing is created in application schemas**, and
nothing is (re)created per session — a connect is about two backend round
trips. `dbsaci check --user <U>` reports whether the dictionary is in place for
a login.

## Impersonated Oracle version

`DBSACI_ORACLE_VERSION` (`--oracle-version`) picks which release dbSaci claims to
be — `19` (default) or `11`. It changes the banner, the `AUTH_VERSION_*` values,
and the auth-verifier family so that both modern and 11g-era clients negotiate
successfully.

## Health & metrics

With `DBSACI_HEALTH_ADDR` set, dbSaci serves these dependency-free endpoints:

| Path | Purpose |
| --- | --- |
| `GET /healthz` | process is up |
| `GET /readyz` | selected backend reachable |
| `GET /metrics` | Prometheus text format |
| `GET /sessions` | JSON list of live Oracle sessions — `id`, `addr`, `user`, `age_seconds` |
| `DELETE /sessions/<id>` | abort one session (drops its backend connection, releasing any locks it held). Requires `Authorization: Bearer <token>` when the health port is not loopback. |

Idle clients are reaped after `--idle-timeout-ms` (`DBSACI_IDLE_TIMEOUT_MS`,
default 15 min; `0` disables). The effective value is logged at startup.

## Preflight diagnostics

On **PostgreSQL**, on its first backend connection dbSaci logs a one-time check
of the target database: whether `orafce` is installed, the effective `search_path`, and
whether the login user's schema contains any upper/mixed-case identifiers (see
below). A missing assumption shows up here as one line instead of an opaque
PostgreSQL error later.

On **MariaDB** the equivalent is `dbsaci check --user <U>` — server version,
case sensitivity (`lower_case_table_names`), the login's schema, the data
dictionary — which `serve` also runs at startup for every configured login.

## Identifier case

PostgreSQL folds unquoted identifiers to **lower** case; Oracle folds them to
**UPPER**. dbSaci bridges this by mapping an Oracle client's quoted ALL-CAPS
name (`"EMPLOYEES"`) to its lower-case form (`"employees"`) — so it lines up
with a PostgreSQL schema that uses ordinary lower-case identifiers, which is the
normal PostgreSQL convention. Quoted **mixed**-case names (`"MixedCase"`) stay
case-sensitive on both sides, as they are in Oracle.

The practical rule: **use lower-case identifiers in the target schema.** A
table created in PostgreSQL as `"Employees"` (quoted, mixed case) is not
reachable from an Oracle client, exactly as it would not be in Oracle itself.

On **MariaDB** dbSaci applies Oracle's rule once, when it reads a statement:
every **unquoted** word is upper-cased, a **quoted** identifier is taken exactly
as written — whatever the word is (table, view, sequence, alias, schema,
column). So `CREATE VIEW v`, `DROP TABLE emp`, `REFERENCES emp(id)`,
`seq.NEXTVAL` and `SELECT E.ID FROM emp e` all reach the same backend object
however they are spelled. Literals, comments and binds are never touched.

How those Oracle names are *stored* matters only on a server with
case-sensitive table names (`lower_case_table_names=0`, the Linux default):

- `--identifier-case upper` (default): MariaDB names are the Oracle names
  (`EMP`, `"MixedCase"`). The backend schema *is* the Oracle schema.
- `--identifier-case lower`: Oracle-normal names are stored in lower case
  (`emp`), for schemas authored in the MariaDB convention.

A server with `lower_case_table_names=1|2` stores everything in lower case
itself; dbSaci detects that and maps names back accordingly (quoted mixed-case
names lose their case there). `dbsaci check` explains what it found.

## Time zones

dbSaci follows Oracle's model. `ALTER SESSION SET TIME_ZONE = …` sets the
session zone — a named IANA region (`'America/Sao_Paulo'`), a fixed offset
(`'-03:00'`), or `'local'`. `SESSIONTIMEZONE`, `DBTIMEZONE` and
`SYS_CONTEXT('USERENV', 'SESSIONTIMEZONE')` report it. `CURRENT_TIMESTAMP` /
`CURRENT_DATE` are in the session zone; `SYSTIMESTAMP` / `SYSDATE` are in the
database zone (UTC).

PostgreSQL `timestamptz` columns are converted to the session zone on the wire
— with per-instant, DST-correct offsets for named regions — so a view returning
one no longer needs an explicit `AT TIME ZONE` / `::timestamp` cast, and the
Oracle JDBC thin driver does not need `oracle.jdbc.timezoneAsRegion=false`. PG
`timestamp` (no zone) is returned unchanged.

## Upgrading from 0.2

0.3.0 changes the MariaDB model; PostgreSQL deployments are not affected by the
points below. On MariaDB:

- **MariaDB 11.8+ is required.** Older servers are unsupported.
- **Schema names follow the identifier case.** A login `APP` works in the
  database `APP` (default `--identifier-case upper`). A 0.2.x database named
  `app` on a case-sensitive server (`lower_case_table_names=0`) needs either
  `--identifier-case lower` or renaming to `APP`.
- **The dictionary moved to `dbsaci_sys`.** Run `dbsaci install` once per
  server; add `--drop-legacy` to remove the per-schema views and functions 0.2.x
  created in every user schema.
- **Bare `NUMBER` is now `DECIMAL`.** Columns dbSaci creates from a bare
  `NUMBER` are `DECIMAL(65,30)` (MariaDB's Oracle mode made them a binary
  `DOUBLE`); `NUMBER(p,s)` becomes `DECIMAL(p,s)`.
- **`--db-name` is only a fallback** database for logins without their own.

Afterwards, run `dbsaci check --user <U>` for each login.
