# Orgkeep demo stack

Everything needed to try Orgkeep on one machine, with demo organisations, accounts and catalogs:

```
docker compose up -d --build
```

The first start takes a minute or two (Keycloak creates its database, Orgkeep creates the realm and the demo data,
the demo APIs are built from their sources). `docker compose ps` shows every service `healthy` or `running` once it
is ready.

> A demo, not a production setup: fixed passwords and secrets, plain HTTP, Keycloak exposed directly. See
> [Going further](#going-further).

## What runs

| Service | URL | What it is |
|---|---|---|
| `orgkeep` | http://localhost:8284 | Orgkeep: the dashboard, the REST API under `/api`, Swagger UI under `/q/swagger-ui` |
| `keycloak` | http://localhost:8280 | Keycloak 26 in production mode (`start`), with the `orgkeep` theme. Admin console: `admin` / `admin` |
| `postgres` | (internal) | The database of Keycloak. Orgkeep itself has no database: everything is stored in Keycloak |
| `mailpit` | http://localhost:8025 | Catches every email of the realm (invitations, password resets) |
| `greetings-api-spring` | http://localhost:8290/greetings | A demo API of a realm owner, Spring Boot |
| `greetings-api-vertx` | http://localhost:8291/greetings | The same API in Vert.x |
| `greetings-api-quarkus` | http://localhost:8293/greetings | The same API in Quarkus |
| `gateway-go` | http://localhost:8292/greetings | A demo API gateway in Go, in front of `greetings-api-spring` (phantom token) |

Images:
- `ghcr.io/orgkeep/orgkeep` (core + dashboard) and `ghcr.io/orgkeep/orgkeep-keycloak` (Keycloak + theme) are
  pulled from the GitHub Container Registry;
- the demo APIs are built from the folders next to this one (`build:` in the compose file).

The Orgkeep version is `ORGKEEP_VERSION`, by default the latest release (`0.4.0`):

```
ORGKEEP_VERSION=0.4.0 docker compose up -d --build
```

## Accounts

Realm `demo`, every password is `password`:

| Account | Who | What to look at |
|---|---|---|
| `realm-owner` | Alice Martin, the realm owner | The dashboard: organisations, catalogs, products, login client |
| `org-owner` | Bob Durand, owner of the organisation `acme` | The dashboard: members and teams of `acme` |
| `org-user` | Claire Petit, a plain member of `acme` | Gets the product `billing` of the catalog `products` |
| `paul` | Paul Lefebvre, team `sales` of `acme` | Tokens for the demo APIs: catalogs `prod` and `sandbox` |
| `emma` | Emma Roux, team `accounting` of `acme` | Every feature of `billing` |

Keycloak admin console: `admin` / `admin` (realm `master`). The realm owner can also open the console of the realm
`demo` only, from the **Configuration** page of the dashboard, tab **Applications**.

## Try the demo APIs

1. Get a token for Paul, through the login client of the realm (clientId `demo`; the password grant is enabled for
   the demo only):

   ```
   TOKEN=$(curl -s http://localhost:8280/realms/demo/protocol/openid-connect/token \
     -d grant_type=password -d client_id=demo -d username=paul -d password=password \
     -d "scope=openid prod" | jq -r .access_token)
   ```

2. Call the APIs:

   ```
   curl -s http://localhost:8290/greetings -H "Authorization: Bearer $TOKEN" | jq
   ```

   The answer says how the token was verified (`"verification": "jwt (offline)"`), its size, Paul's rights in the
   catalog `prod` (`billing:search`, `shop:write`...) and his quotas (`prod.billing.search`...). Same on 8291
   (Vert.x), 8293 (Quarkus) and 8292 (through the gateway, header `X-Gateway-Token: passthrough`).

3. Call an endpoint protected by a feature and counted against the quota pools of the token. Paul has two pools on
   `billing:search`: `/` (200 a day, shared with his whole organisation) and `/sales` (50 a day, his team):

   ```
   for i in $(seq 1 51); do
     curl -s -o /dev/null -w "%{http_code}\n" http://localhost:8290/billing/search -H "Authorization: Bearer $TOKEN"
   done
   ```

   Fifty `200`, then a `429` (with a `Retry-After`) whose body names the full pool, `"fullPools": ["/sales"]`.
   Emma, whose team has no pool of its own, still gets a `200` on `/billing/search`; she gets a `403` on
   `/shop/search` (her team does not give the feature `shop:search`). On `/shop/search`, Paul's pool of the
   organisation is soft (100 a day): past 100 the calls stay `200`, with a growing `"overage"`. Every API keeps its
   own counters (8290, 8291 and 8293; 8292 goes to those of 8290). How an API does it:
   [Integrating your applications and APIs](https://orgkeep.org/docs/latest/guides/integrators/).

4. Switch to lightweight tokens: in the dashboard, as `realm-owner`, **Configuration** page, tab
   **Tokens**, turn on **Lightweight tokens**. Ask for a new token (step 1) and call again, the counted endpoints included (the counters go on):
   - 8290, 8291 and 8293 answer `"verification": "introspection"`: a token of about 800 bytes instead of about 1 900,
     the same rights, read by introspection;
   - 8292 answers `X-Gateway-Token: introspection`, then `cache`: the gateway swapped the lightweight token for the
     full one, and the API behind it verified the full one offline.

The APIs introspect with the credentials of the catalog `prod`, whose secret is set by the demo
(`prod-demo-secret`, `sandbox-demo-secret` for `sandbox`). Generating a new secret in the dashboard (page of the
catalog) breaks them until their `CATALOG_CLIENT_SECRET` / `CATALOG_SECRETS` is changed in `docker-compose.yaml`.

More about each one in its README: [`greetings-api-spring`](../greetings-api-spring),
[`greetings-api-vertx`](../greetings-api-vertx), [`greetings-api-quarkus`](../greetings-api-quarkus),
[`gateway-go`](../gateway-go).

## The API of Orgkeep

- Swagger UI: http://localhost:8284/q/swagger-ui, **Authorize** with a username and a password (`realm-owner` /
  `password`).
- OpenAPI contract: http://localhost:8284/q/openapi
- The requests of `orgkeep-core/src/test/http/demo.http` (in [orgkeep](https://github.com/orgkeep/orgkeep)) target the core alone in dev (port 8282): replace the port
  with 8284.

## How it is wired

- **Two URLs for Keycloak.** The browser and the tokens use `http://localhost:8280` (`KC_HOSTNAME`): that is the
  issuer of every token. The containers reach Keycloak as `http://keycloak:8080`, since `localhost` is the
  container itself. `KC_HOSTNAME_BACKCHANNEL_DYNAMIC` makes Keycloak give them internal URLs for the keys and the
  introspection, while keeping the public issuer. Each container is therefore given both: `KEYCLOAK_URL` (where to
  connect) and the public URL (`ORGKEEP_KEYCLOAK_PUBLIC_URL` for Orgkeep, `KEYCLOAK_ISSUER` for the demo APIs).
- **Startup order.** `postgres` → `keycloak` (healthy on its `/health/ready`) → `orgkeep` (healthy once it has
  created the realm `demo`) → the demo APIs, which read the keys of the realm at startup.
- **Demo data** comes from `ORGKEEP_DEMO_ENABLED=true`: Orgkeep creates the organisation `acme`, its members, the
  catalogs `prod` and `sandbox` with their products and teams. Only when missing: a restart keeps everything,
  including what was changed in the dashboard.
- **The dashboard client.** Not demo data: with `ORGKEEP_DASHBOARD_URL` set, Orgkeep creates the Keycloak client
  `orgkeep-dashboard` at startup (Keycloak generates its secret) and repairs it at each startup, in any installation.
- **How Orgkeep calls Keycloak.** At runtime, as the service account of the client `orgkeep-admin` of the realm
  `demo` (`ORGKEEP_KEYCLOAK_CLIENT_SECRET`), which can only administer that realm. The admin of `master`
  (`KEYCLOAK_ADMIN_USER` / `KEYCLOAK_ADMIN_PASSWORD`) only serves the first startup, to create the realm and that
  client. On every restart Orgkeep logs a warning that these two variables are not used: expected in the demo; outside
  a demo, remove them after the first startup.
- **Emails** go from Keycloak to Mailpit (`ORGKEEP_SMTP_*`): invite a member in the dashboard, then open
  http://localhost:8025.

Every variable of the `orgkeep` service is described in the README of
[orgkeep-core](https://github.com/orgkeep/orgkeep/tree/main/orgkeep-core) (configuration of the API) and
[orgkeep-dashboard](https://github.com/orgkeep/orgkeep/tree/main/orgkeep-dashboard) (the dashboard client).

## Start over

```
docker compose down -v
```

`-v` removes the volume of PostgreSQL: the next start creates a new realm with the demo data. Without it, the data
is kept between restarts.

## Build the images yourself

To run unreleased changes, build the Orgkeep images from a clone of [orgkeep](https://github.com/orgkeep/orgkeep).
They get the same names as the published ones, tagged with the version of its `pom.xml`:

```
cd orgkeep && mvn package -Pdocker -DskipTests      # the images of the core and of the dashboard
cd orgkeep-theme && docker build -t ghcr.io/orgkeep/orgkeep-keycloak:$(mvn -q help:evaluate -Dexpression=project.version -DforceStdout) .
```

Then start the compose with that version, for example:

```
ORGKEEP_VERSION=0.5.0-SNAPSHOT docker compose up -d --build
```

(The compose runs `ghcr.io/orgkeep/orgkeep`, the core and the dashboard; `ghcr.io/orgkeep/orgkeep-core` is the image
of the API alone.)

## With TLS on every hop

```
docker compose -f docker-compose.yaml -f docker-compose.tls.yaml up -d --build
```

Still one command, nothing to install or generate by hand. Adds Caddy in front of Keycloak and Orgkeep: the
dashboard on https://dashboard.localhost:8443, Keycloak on https://login.localhost:8443. `*.localhost` resolves to
the host automatically in modern browsers, no `/etc/hosts` entry needed. Every hop is encrypted, and verified against
an internal certificate authority (CA):

```
browser --TLS--> Caddy --TLS--> Keycloak --TLS--> PostgreSQL
                       \--TLS--> Orgkeep --TLS--> Keycloak
demo APIs, gateway --TLS--> Keycloak
```

It is the tested reference for the [production deployment guide](https://orgkeep.org/docs/latest/deploy/production/).
The plain ports are closed: Keycloak and Orgkeep only listen in HTTPS, `8280` and `8284` are no longer published
(this needs Docker Compose 2.24 or later): Keycloak and Orgkeep are only reachable through Caddy, on `8443`.

Left out, since this is a local demo: the calls to the demo APIs (`8290` to `8293`) and from the gateway to its API
stay in HTTP, and so do the emails to Mailpit.

**Certificates.** The one-shot service `certs` runs `generate-certs.sh` and writes into named volumes: `ca` (the CA
certificate and a Java trust store, public, mounted by every service that verifies a certificate) and one volume
per component for its certificate and private key (`keycloak_cert`, `orgkeep_cert`, `postgres_cert`), mounted by
that component only. They hold an internal CA and one certificate per component (`keycloak`, `orgkeep`, `postgres`),
valid for ten years. The key of the CA is thrown away once they are signed, and each private key is readable by the
user of its container only. A restart keeps the files while they are valid. To make new ones, remove the volumes:
`docker compose -f docker-compose.yaml -f docker-compose.tls.yaml down -v` (the database goes with it, the next start
creates a new realm). The demo APIs trust the CA through a Java trust store made by the same script
(`JAVA_TOOL_OPTIONS`), the Go gateway through `SSL_CERT_FILE`. PostgreSQL accepts only TLS connections from the
network (`hostssl` in `pg_hba.conf`) and Keycloak checks its certificate (`sslmode=verify-full`). If `certs` fails on
`-jdktrust`, your cached `postgres:16` image is old: `docker compose pull postgres`.

**Caddy's certificate.** The one the browser sees is made by Caddy itself, signed by Caddy's own local CA, which the
browser does not know: it warns once for each host. To trust it instead, after the first start:

```
docker compose -f docker-compose.yaml -f docker-compose.tls.yaml cp caddy:/data/caddy/pki/authorities/local/root.crt .
```

and import `root.crt` as a trusted root in the browser or the OS.

**A token in this variant.** The issuer is now `https://login.localhost:8443/realms/demo`, so the token URL of
[Try the demo APIs](#try-the-demo-apis) becomes:

```
TOKEN=$(curl -s --cacert root.crt https://login.localhost:8443/realms/demo/protocol/openid-connect/token \
  -d grant_type=password -d client_id=demo -d username=paul -d password=password \
  -d "scope=openid prod" | jq -r .access_token)
```

With `curl -k` instead of `--cacert root.crt` if you did not copy Caddy's root. The demo APIs are called the same
way, in HTTP, on `8290` to `8293`. If `curl` cannot resolve `login.localhost` on your system (some do not resolve
`*.localhost` outside the browser), add `--resolve login.localhost:8443:127.0.0.1`.

At startup, the `orgkeep` logs show three WARNs (demo enabled, Swagger UI login, weak password policy): expected
here, since this variant keeps every demo setting on while using an `https` dashboard URL. See
`docker-compose.tls.yaml` and the guide's "Never in production" section.

## Going further

What this demo leaves out, and a real deployment needs:
- **TLS on every hop**, as in the [TLS variant](#with-tls-on-every-hop) (except the demo APIs and the emails), but
  with certificates from your own CA or a public one, and `KC_HOSTNAME` / `ORGKEEP_KEYCLOAK_PUBLIC_URL` set to the
  public HTTPS URL: see the [production deployment guide](https://orgkeep.org/docs/latest/deploy/production/);
- **secrets** out of the compose file: Keycloak admin, database;
- **no demo data** (`ORGKEEP_DEMO_ENABLED` unset): set `ORGKEEP_DASHBOARD_URL` to the public URL of the dashboard (the
  client is created by Orgkeep, see the
  [configuration reference](https://orgkeep.org/docs/latest/reference/configuration/)), and set
  `ORGKEEP_OWNER_TEMPORARY_PASSWORD` to `true` (the default) so that the realm owner chooses a password at the first
  login;
- a real SMTP server (`ORGKEEP_SMTP_*`);
- the default password policy (`ORGKEEP_LOGIN_PASSWORD_MIN_LENGTH` unset, or `12`): this demo turns it off so the
  fixed demo accounts (all `password`) keep working.
