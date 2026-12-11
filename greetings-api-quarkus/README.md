# greetings-api-quarkus

An API of a realm owner, protected by Orgkeep, in Quarkus (the same greetings API as in
[Spring](../greetings-api-spring) and [Vert.x](../greetings-api-vertx)), with Quarkus OIDC.

It accepts both kinds of access tokens Orgkeep can give, and chooses token by token:

| Token received | How Orgkeep marks it | Verification | Calls to Keycloak |
|---|---|---|---|
| full JWT: roles, catalogs, quotas, profile | no marker | offline, with the keys of Keycloak (JWKS) | none per request |
| lightweight JWT: nothing but the token itself | `"lightweight": true` | introspection (RFC 7662), cached | one per token |

This is what an API needs while the realm owner switches to lightweight tokens (both kinds arrive), and afterwards:
a full token, from a client that is not in lightweight mode, still costs no call to Keycloak.

`GET /greetings` says hello and returns what the API read: how the token was verified, the size of the
`Authorization` header, the rights of the user in the catalog of the API (`resource_access.prod.roles`) and the quotas
and parameters of its products (the claims named after the catalog: `prod.billing`, `prod.billing.search`...).

## Run it

The demo of Orgkeep must run: `mvn quarkus:dev` in `orgkeep-dashboard` (Keycloak on 8280, dashboard on 8284), or the
demo compose in [`../docker-compose`](../docker-compose). Accounts: `realm-owner` / `password` in the dashboard,
`paul` / `password` for the tokens.

1. In the dashboard, as `realm-owner`: page of the catalog **prod**, **Generate a secret**. The API introspects with
   the credentials of its catalog (client ID `prod`): Keycloak only lets a client introspect the tokens it is the
   audience of, and the catalog is in the audience of every token carrying one of its roles.
2. Run the API with this secret:

   ```
   CATALOG_CLIENT_SECRET=<the secret> mvn quarkus:dev
   ```

   Without the secret, the API starts and accepts only full tokens: a lightweight token gets a `401` (a warning says
   so). The API listens on port 8293 (`PORT`). The other environment variables have the demo as defaults:
   `KEYCLOAK_ISSUER` (`http://localhost:8280/realms/demo`, the issuer of the tokens), `KEYCLOAK_URL` (the realm as the
   API reaches it, for its keys and the introspection: the issuer by default, an internal URL in Docker), `CATALOG`
   (`prod`).
3. Requests 1 and 2 of [`greetings.http`](greetings.http): a full token, `"verification": "jwt (offline)"`.
4. In the dashboard, **Configuration** page, tab **Tokens**, turn on **Lightweight tokens**. Requests 1 and 2 again,
   with a new token: `"verification": "introspection"`, the same rights, a smaller header.

In the demo compose, the API already runs on 8293, with the secret the demo sets on the catalog `prod`
(`prod-demo-secret`): skip steps 1 and 2. To build its image alone:
`docker build -t ghcr.io/orgkeep/greetings-api-quarkus .`

## The library

The token is read by [orgkeep-token](https://github.com/orgkeep/orgkeep-token) (`orgkeep-token-quarkus`, on Maven
Central), not by code of this example: the roles of the catalog for both kinds of tokens, the choice of the tenant,
`@RequiresFeature`, the current token and the quota counters. See its README for the details and the compatibility
table. It is a plain library (CDI beans and a Jandex index, not a Quarkus extension): the OIDC configuration stays in
this application. The version is the property `orgkeep-token.version` of the [`pom.xml`](pom.xml):

```xml
<dependency>
    <groupId>org.orgkeep</groupId>
    <artifactId>orgkeep-token-quarkus</artifactId>
    <version>${orgkeep-token.version}</version>
</dependency>
```

## How it chooses: two OIDC tenants

Quarkus OIDC can serve several tenants (several OIDC configurations) in one application.
[`application.properties`](src/main/resources/application.properties) declares two:

- the **default tenant** verifies full tokens, offline only: signature with the keys of Keycloak, issuer, expiry, and
  the catalog in the audience (`quarkus.oidc.token.audience`: a token without the catalog is refused with a `401`);
- the tenant **`lightweight`** introspects, with the credentials of the catalog.

The `TenantResolver` of the library picks one for each request: `lightweight` when the payload of the bearer token has
`"lightweight": true`, the default tenant otherwise. It is the counterpart of the `AuthenticationManagerResolver` of
the Spring example. It is registered by a build property, `orgkeep.token.lightweight-tenant-resolver.enabled=true`
(an application with its own `TenantResolver` leaves it out and calls `QuarkusLightweight.isMarked(bearer)` in it).

The marker is read **before** the token is verified. That is safe because both tenants verify it: removing the marker
of a lightweight token breaks its signature (the default tenant refuses it); adding it to a forged token sends it to
Keycloak, which answers `"active": false` (a `401`).

Two settings are there for a reason:

- `quarkus.oidc.lightweight.token.require-jwt-introspection-only=true`: a lightweight token is a JWT, and a JWT is
  normally verified with the keys, which would accept it (valid signature) with nothing in it. With this setting the
  tenant **always** introspects it and never accepts it on its own, empty, claims.
- `allow-jwt-introspection=false` and `allow-opaque-token-introspection=false` on the default tenant: without them,
  Quarkus OIDC introspects, through the discovered endpoint and without a secret, a JWT signed by an unknown key (or
  an opaque token). The default tenant must stay offline.

A marked token goes to the `lightweight` tenant even when `CATALOG_CLIENT_SECRET` is empty: Keycloak refuses the
introspection and the API answers `401`. It never falls back to the default tenant.

The cache of the introspection answers is the one of Quarkus OIDC (`quarkus.oidc.token-cache.*`, off by default):
the library adds no cache of its own here (the Spring example uses the cache of its library module, the Vert.x one has
its own). Several calls with the same lightweight token
give one introspection in Keycloak.

## Feature-protected endpoints

Two endpoints, each needing a feature of the catalog `prod` (the role `<product>:<feature>` in
`resource_access.prod.roles`, which the library turns into the roles of the identity: no
`quarkus.oidc.roles.role-claim-path` needed):

| Endpoint | Feature |
|---|---|
| `GET /billing/search` | `billing:search` |
| `GET /shop/search` | `shop:search` |

[`SearchResource`](src/main/java/org/orgkeep/demo/greetings/SearchResource.java) reads
`@RequiresFeature("billing:search")` (the same as `@RolesAllowed("billing:search")`). No valid token: `401`. A valid token without the feature: `403`, and nothing is
counted.

## Counting against the pools

Orgkeep does not count usage: it puts the pools in the token (`prod.billing.search`, `prod.shop.search`...) and the API
counts. [`SearchResource`](src/main/java/org/orgkeep/demo/greetings/SearchResource.java) calls
`QuotaCounter.consume(token, "prod", "billing", "search")` with the "all" strategy of the documentation: check every
hard pool; if one is full, answer `429` with `Retry-After` and count nothing; otherwise count every pool, and record
the overage of the soft pools.

- The counter key is `(organisation, catalog, product, feature, pool, UTC period)`, for example
  `acme/prod/billing/search//:2026-12-10`. The organisation is the first alias of the `organization` claim of the
  verified token (no organisation: `403`, `{"error": "no_organisation"}`); catalog, product and feature are
  constants, never taken from the request.
- The counters are in the `InMemoryCounterStore` the library declares by default (a warning at startup says so): one
  instance, forgotten at a restart. An API with several instances declares its own `CounterStore` bean, over a store
  shared by all of them (Redis, a database).
- The call is counted before the work, a failure afterwards is not refunded.
- Reading is lenient: a pool without a valid `quota` or with an unknown `cycle` is not counted and is listed under
  `skipped`, with its reason (`NO_QUOTA`, `UNKNOWN_CYCLE`...). `orgkeep.token.quota.skipped-pools=refuse` refuses the
  call instead, with a `403` `{"error": "unreadable_pool", "skipped": [...]}` (the quota information of the token is
  unusable, retrying will not help).
- A feature without a claim (a permission) answers `200` with no pools.

Try it with Paul (`scope=openid prod`), who has two pools on `billing:search` (`/` 200 a day, `/sales` 50 a day): fifty
calls give `200`, the 51st a `429` with `"fullPools": ["/sales"]`.

```
for i in $(seq 1 51); do
  curl -s -o /dev/null -w "%{http_code}\n" -H "Authorization: Bearer $TOKEN" http://localhost:8293/billing/search
done
```

On `/shop/search` the pool of the organisation is soft (100 a day): past 100, the calls still answer `200`, with
`"overage"` growing in the pool.

The same code serves full and lightweight tokens: `CurrentOrgkeepToken` gives the claims of the JWT or the
introspection answer.

## Parameters

The parameters of a product are in `prod.<product>.params` and the same for the whole organisation. The endpoints
return them as they are in `"params"` (`{}` when there are none), read with `token.catalog("prod").params("billing")`. The demo seed has no parameters: in the dashboard,
add a parameter with a default value to `prod/billing`, then ask for a new token.

## Pitfalls

- **A lightweight token is still a signed JWT.** An API that only verifies JWTs offline accepts it (valid signature,
  issuer and expiry) but finds nothing in it: no user, no rights, no quotas, and an HTTP 200. Such an API must at
  least refuse the tokens marked `"lightweight": true` (the API of Orgkeep answers them a `401`), or introspect them
  as here (`require-jwt-introspection-only`).
- **After an introspection, `JsonWebToken` is the lightweight token itself.** The `JsonWebToken` of the
  `SecurityIdentity` then holds the claims of the lightweight token, which are empty; the claims are in the
  introspection answer, an attribute of the identity (`TokenIntrospection`). The library (`CurrentOrgkeepToken`) reads
  the answer first and never the JWT after an introspection.
- **The roles of an introspected JWT are not read from the introspection answer.** Quarkus OIDC reads them in the
  claims of the JWT (empty for a lightweight token); only an opaque token gets them from the answer.
  A `SecurityIdentityAugmentor` of the library adds the roles of the catalog from the answer, so `@RequiresFeature`
  works for both kinds. The same augmentor refuses (`401`) a token that carries the lightweight marker and was not
  introspected.
- **A token without the catalog of the API** (not asked for, or a user with no right in it) is refused with a `401`
  on both ways: a full token must carry the catalog in its audience (`aud`), and the introspection answers
  `"active": false` for a lightweight one.
- **A service account** should reuse its token until it expires: a new token on every call is a new introspection on
  every call, which the cache cannot absorb.

## Code

- `application.properties`: the library (`orgkeep.token.*`), the two tenants, the issuer, and the secret of the catalog
  (`CATALOG_CLIENT_SECRET`).
- [`SearchResource`](src/main/java/org/orgkeep/demo/greetings/SearchResource.java): features, counters, parameters.
- [`GreetingsResource`](src/main/java/org/orgkeep/demo/greetings/GreetingsResource.java): `GET /greetings`.

## Tests

`mvn verify`: a `@QuarkusTest` of the endpoints with a test identity (`@TestSecurity` with the augmentor of the library,
claims as in a token): no Keycloak needed, the OIDC tenants are disabled in the test profile. The choice of the tenant
and the introspection are checked by hand against the demo.
