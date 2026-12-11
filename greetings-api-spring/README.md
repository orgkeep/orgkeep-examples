# greetings-api-spring

An API of a realm owner, protected by Orgkeep, in Spring Boot (the same greetings API may come in other stacks).

It accepts both kinds of access tokens Orgkeep can give, and chooses token by token:

| Token received | How Orgkeep marks it | Verification | Calls to Keycloak |
|---|---|---|---|
| full JWT: roles, catalogs, quotas, profile | no marker | offline, with the keys of Keycloak (JWKS) | none per request |
| lightweight JWT: nothing but the token itself | `"lightweight": true` | introspection (RFC 7662), cached until the token expires | one per token |

This is what an API needs while the realm owner switches to lightweight tokens (both kinds arrive), and afterwards:
a full token, from a client that is not in lightweight mode, still costs no call to Keycloak.

`GET /greetings` says hello and returns what the API read: how the token was verified, the size of the
`Authorization` header, the rights of the user in the catalog of the API (`resource_access.prod.roles`) and the quotas
and parameters of its products (the claims named after the catalog: `prod.billing`, `prod.billing.search`...).

## What a lightweight token changes

The size of the token sent on **every** request, in a header. Proxies and servers limit a header, often to 8 KB
(nginx, Tomcat, many gateways), and a full token grows with the catalogs, products and features of the user. A
lightweight token keeps the same small size; the content comes in the **body** of the introspection, server to
server, once per token thanks to the cache, where the size does not matter.

Measured on the demo, for Paul with `scope=openid prod sandbox` (two catalogs, two products each), both tokens sent to
the same running API:

| | `"verification"` | `Authorization` header | Rights and quotas read |
|---|---|---|---|
| full token | `jwt (offline)` | 2 244 bytes | yes |
| lightweight token | `introspection` | 812 bytes, whatever the number of products | yes |

Two requests with the same lightweight token: one introspection, then one from the cache (see the logs,
`Introspection call to Keycloak` / `Introspection from the cache`).

What it does **not** change: the API still sees every catalog the token carries, in the answer of the introspection.
To see less, the application asks for fewer catalogs (`scope=openid prod`).

## Run it

The demo of Orgkeep must run: `mvn quarkus:dev` in `orgkeep-dashboard` (Keycloak on 8280, dashboard on 8284), or the
demo compose in [`../docker-compose`](../docker-compose). Accounts: `realm-owner` / `password` in the dashboard, `paul` / `password` for the
tokens.

1. In the dashboard, as `realm-owner`: page of the catalog **prod**, **Generate a secret**. The API introspects with
   the credentials of its catalog (client ID `prod`): Keycloak only lets a client introspect the tokens it is the
   audience of, and the catalog is in the audience of every token carrying one of its roles.
2. Run the API with this secret:

   ```
   CATALOG_CLIENT_SECRET=<the secret> mvn spring-boot:run
   ```

   Without the secret, the API starts and accepts only full tokens (a warning says so). The API listens on port
   8290 (`SERVER_PORT`). The other environment variables have the demo as defaults: `KEYCLOAK_ISSUER`
   (`http://localhost:8280/realms/demo`, the issuer of the tokens), `KEYCLOAK_URL` (the realm as the API reaches it,
   for its keys and the introspection: the issuer by default, an internal URL in Docker), `CATALOG` (`prod`).
3. Requests 1 and 2 of [`greetings.http`](greetings.http): a full token, `"verification": "jwt (offline)"`.
4. In the dashboard, **Configuration** page, tab **Tokens**, turn on **Lightweight tokens**. Requests 1 and 2 again, with a new token:
   `"verification": "introspection"`, the same rights, a smaller header.

In the demo compose, the API already runs on 8290, with the secret the demo sets on the catalog `prod`
(`prod-demo-secret`): skip steps 1 and 2. To build its image alone: `docker build -t ghcr.io/orgkeep/greetings-api-spring .`

## The library

The token is read by [orgkeep-token](https://github.com/orgkeep/orgkeep-token) (`orgkeep-token-spring`, on Maven
Central), not by code of this example: the roles of the catalog as authorities, the audience check, the introspection
with its cache, the choice between the two ways, `@RequiresFeature` and the quota counters. See its README for the
details and the compatibility table. This example only wires it (the version is the property `orgkeep-token.version`
of the [`pom.xml`](pom.xml)):

```xml
<dependency>
    <groupId>org.orgkeep</groupId>
    <artifactId>orgkeep-token-spring</artifactId>
    <version>${orgkeep-token.version}</version>
</dependency>
```

The configuration is in [`application.properties`](src/main/resources/application.properties): the catalog
(`orgkeep.token.catalog`), the secret of the catalog client (`orgkeep.token.introspection.client-secret`) and, because
Keycloak is not reached by the name of its issuer in Docker, the keys and introspection URLs.

## Feature-protected endpoints

Two endpoints, each needing a feature of the catalog `prod` (the role `<product>:<feature>` in
`resource_access.prod.roles`):

| Endpoint | Feature |
|---|---|
| `GET /billing/search` | `billing:search` |
| `GET /shop/search` | `shop:search` |

The library turns the roles of the catalog into Spring authorities, with no prefix, for both kinds of tokens (the JWT,
or the answer of the introspection). [`SearchController`](src/main/java/org/orgkeep/demo/greetings/SearchController.java)
states the feature with `@RequiresFeature("billing:search")` (method security, enabled in
[`SecurityConfig`](src/main/java/org/orgkeep/demo/greetings/SecurityConfig.java) with `@EnableMethodSecurity`): the
same as `hasAuthority("billing:search")` in the request rules. No valid token: `401`. A valid token without the
feature: `403`, and nothing is counted.

## Counting against the pools

Orgkeep does not count usage: it puts the pools in the token (`prod.billing.search`, `prod.shop.search`...) and the API
counts. [`SearchController`](src/main/java/org/orgkeep/demo/greetings/SearchController.java) calls
`QuotaCounter.consume(token, "prod", "billing", "search")` with the "all" strategy of the documentation: check every
hard pool; if one is full, `429` with `Retry-After` and nothing counted; otherwise count every pool, and record the
overage of the soft pools.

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
  curl -s -o /dev/null -w "%{http_code}\n" -H "Authorization: Bearer $TOKEN" http://localhost:8290/billing/search
done
```

On `/shop/search` the pool of the organisation is soft (100 a day): past 100, the calls still answer `200`, with
`"overage"` growing in the pool.

The same code serves full and lightweight tokens: the `OrgkeepToken` parameter of the controllers holds the claims of
the JWT or of the introspection answer.

## Parameters

The parameters of a product are in `prod.<product>.params` and the same for the whole organisation. The endpoints
return them as they are in `"params"` (`{}` when there are none), read with `token.catalog("prod").params("billing")`.
The demo seed has no parameters: in the dashboard, add a parameter with a default value to `prod/billing`, then ask for
a new token.

## How it chooses

The library declares a `LightweightTokenResolver`, an `AuthenticationManagerResolver`: for each request, it reads the
claim `lightweight` of the bearer token and picks the JWT decoder or the introspection. Spring Boot does not let a
library change the filter chain of the application, so [`SecurityConfig`](src/main/java/org/orgkeep/demo/greetings/SecurityConfig.java)
plugs it in with one line:

```java
.oauth2ResourceServer(server -> server.authenticationManagerResolver(tokenResolver))
```

Without that line, full tokens still work and a lightweight token is refused with a `401`, never accepted with no
rights.

The marker is read **before** the token is verified. That is safe because both ways verify it: removing the marker of
a lightweight token breaks its signature (the JWT way refuses it); adding it to a forged token sends it to Keycloak,
which answers `"active": false` (an unsigned token carrying the marker gets a `401`).

## Pitfalls

- **A lightweight token is still a signed JWT.** An API that only verifies JWTs offline accepts it (valid signature,
  issuer and expiry) but finds nothing in it: no user, no rights, no quotas, and an HTTP 200. Such an API must at
  least refuse the tokens marked `"lightweight": true` (the API of Orgkeep answers them a `401`), or introspect them
  as here. The library does both: its JWT validators refuse a marked token, and the resolver introspects it.
- **Spring Security does not cache the introspection.** Without a cache, each request is a call to Keycloak. The
  library keeps each answer until the token expires (and at most `orgkeep.token.introspection.cache.max-ttl`, five
  minutes by default; a bounded cache). A token revoked in Keycloak stays valid in the cache until its entry expires.
- **A token without the catalog of the API** (not asked for, or a user with no right in it) is refused with a `401`
  on both ways: a full token must carry the catalog in its audience (`aud`, checked by the library), and the
  introspection answers `"active": false` for a lightweight one.
- **Any non-`200` answer of the introspection is a `401`**, not only `"active": false`: for instance a member who left
  the organisation (Keycloak answers `400`).
- **A service account** should reuse its token until it expires: a new token on every call is a new introspection on
  every call, which the cache cannot absorb.

## Code

- [`SecurityConfig`](src/main/java/org/orgkeep/demo/greetings/SecurityConfig.java): the filter chain, with the
  resolver of the library.
- [`SearchController`](src/main/java/org/orgkeep/demo/greetings/SearchController.java): features, counters, parameters.
- [`GreetingsController`](src/main/java/org/orgkeep/demo/greetings/GreetingsController.java): reads the claims the same
  way for both kinds (the `OrgkeepToken` parameter).
- `application.properties`: the issuer, the catalog, and its secret (`CATALOG_CLIENT_SECRET`).
- [`SearchControllerTest`](src/test/java/org/orgkeep/demo/greetings/SearchControllerTest.java): the endpoints with a
  test JWT, no Keycloak. The introspection and the choice of the way are checked by hand against the demo.
