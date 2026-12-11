# greetings-api-vertx

The greetings API of a realm owner, protected by Orgkeep, in Vert.x 5 with `vertx-auth-oauth2`. The same API as
[`greetings-api-spring`](../greetings-api-spring), and the same behaviour: it accepts both kinds of access tokens
Orgkeep can give, and chooses token by token.

| Token received | How Orgkeep marks it | Verification | Calls to Keycloak |
|---|---|---|---|
| full JWT: roles, catalogs, quotas, profile | no marker | offline, with the keys of Keycloak (JWKS) | none per request |
| lightweight JWT: nothing but the token itself | `"lightweight": true` | introspection (RFC 7662), cached until the token expires | one per token |

`GET /greetings` says hello and returns what the API read: how the token was verified, the size of the
`Authorization` header, the rights of the user in the catalog of the API (`resource_access.prod.roles`) and the quotas
and parameters of its products (the claims named after the catalog: `prod.billing`, `prod.billing.search`...).

Measured on the demo, for Paul with `scope=openid prod sandbox`, both tokens sent to the same running API:

| | `"verification"` | `Authorization` header | Rights and quotas read |
|---|---|---|---|
| full token | `jwt (offline)` | 2 244 bytes | yes |
| lightweight token | `introspection` | 812 bytes, whatever the number of products | yes |

## The pitfalls of vertx-auth-oauth2

Vert.x needs more care than Spring here, which is the point of this example.

- **With the keys of Keycloak loaded, a provider never introspects a JWT.** `OAuth2Auth.authenticate` validates a JWT
  offline as soon as it has keys, and only introspects what it cannot decode. A lightweight token is a signed JWT:
  it passes, with nothing in it (no user, no rights, an HTTP 200). Hence **two providers**
  ([`TokenVerifier`](src/main/java/org/orgkeep/demo/greetings/TokenVerifier.java)): one with the keys for the full
  tokens, one without any key for the lightweight ones, which takes every token as opaque and introspects it.
- **The OpenID discovery sets the introspection endpoint too.** A provider created by `OpenIDConnectAuth.discover`
  introspects a JWT it refused offline (a token without the catalog in its audience): a useless call to Keycloak,
  without credentials (`invalid_client`). The offline provider is therefore created without discovery: the keys
  (`/protocol/openid-connect/certs`) and the issuer, nothing else.
- **The audience is checked against the client ID.** Offline, the `aud` of the token must contain the `clientId` of
  the provider: here `prod`, the catalog, which is in the audience of every token carrying one of its roles. A token
  without the catalog is refused, offline as by introspection.
- **No cache for the introspection.** Without one, every request is a call to Keycloak. `TokenVerifier` keeps each
  answer until the token expires (in memory, for the demo; with a maximum size in a real API). A token revoked in
  Keycloak stays valid in the cache until it expires.
- `Introspected client_id doesn't match configured client_id` in the logs is an info of Vert.x, not an error: the
  token was issued to the login client (`demo`), and the API introspects as the catalog (`prod`).

The marker is read before the token is verified, which is safe because both ways verify it: removing the marker of a
lightweight token breaks its signature (the offline way refuses it); adding it to a forged token sends it to
Keycloak, which answers `"active": false` (checked: an unsigned token carrying the marker gets a `401`).

## Feature-protected endpoints

Two endpoints, each needing a feature of the catalog `prod` (the role `<product>:<feature>` in
`resource_access.prod.roles`):

| Endpoint | Feature |
|---|---|
| `GET /billing/search` | `billing:search` |
| `GET /shop/search` | `shop:search` |

The checks come in this order: no valid token `401`, the feature missing `403` (nothing is counted), no organisation in
the token `403` (`{"error": "no_organisation"}`), a pool the library cannot read with the policy `REFUSE` `403`
(`{"error": "unreadable_pool"}`), a hard pool full `429`, then the work. Vert.x has no annotation for
this: [`GreetingsApi`](src/main/java/org/orgkeep/demo/greetings/GreetingsApi.java) checks the feature itself with
`token.catalog("prod").hasFeature("billing", "search")`.

## The library

The token is read by [orgkeep-token](https://github.com/orgkeep/orgkeep-token) (the core module `orgkeep-token`, on
Maven Central, plain Java with no dependency), which reads claims a framework has already verified. There is no Vert.x
module: the example keeps the few lines that convert the verified claims (`JsonObject`) to plain `Map` / `List`
([`Claims`](src/main/java/org/orgkeep/demo/greetings/Claims.java)) and the verification itself
([`TokenVerifier`](src/main/java/org/orgkeep/demo/greetings/TokenVerifier.java)). The version is the property
`orgkeep-token.version` of the [`pom.xml`](pom.xml).

```xml
<dependency>
    <groupId>org.orgkeep</groupId>
    <artifactId>orgkeep-token</artifactId>
    <version>${orgkeep-token.version}</version>
</dependency>
```

## Counting against the pools

Orgkeep does not count usage: it puts the pools in the token (`prod.billing.search`, `prod.shop.search`...) and the API
counts. `QuotaCounter` of the library applies the "all" strategy of the documentation: check every hard pool; if one is
full, answer `429` with `Retry-After` and count nothing; otherwise count every pool, and record the overage of the soft
pools.

- The counter key is `(organisation, catalog, product, feature, pool, UTC period)`, for example
  `acme/prod/billing/search//:2026-12-10`. The organisation is the first alias of the `organization` claim of the
  verified token; catalog, product and feature are constants, never taken from the request.
- The counters are in the `InMemoryCounterStore` of the library, under one lock (the check and the increments are one
  atomic step). The lock is short and never waits on I/O, so it is acceptable on the event loop. An API with several
  instances implements `CounterStore` over a store shared by all of them (Redis, a database).
- The call is counted before the work, a failure afterwards is not refunded.
- Reading is lenient: a pool without a valid `quota` or with an unknown `cycle` is not counted and is listed under
  `skipped`, with its reason (`NO_QUOTA`, `UNKNOWN_CYCLE`...). `new QuotaCounter(store, clock, SkippedPools.REFUSE)`
  refuses the call instead, with a `403` `{"error": "unreadable_pool", "skipped": [...]}` (the quota information of the token is
  unusable, retrying will not help).
- A feature without a claim (a permission) answers `200` with no pools.
- The Vert.x JSON types are converted to plain `Map` / `List` (`Claims.toJava`) before the library reads them.

Try it with Paul (`scope=openid prod`), who has two pools on `billing:search` (`/` 200 a day, `/sales` 50 a day): fifty
calls give `200`, the 51st a `429` with `"fullPools": ["/sales"]`.

```
for i in $(seq 1 51); do
  curl -s -o /dev/null -w "%{http_code}\n" -H "Authorization: Bearer $TOKEN" http://localhost:8291/billing/search
done
```

On `/shop/search` the pool of the organisation is soft (100 a day): past 100, the calls still answer `200`, with
`"overage"` growing in the pool. The same code serves full and lightweight tokens.

## Parameters

The parameters of a product are in `prod.<product>.params` and the same for the whole organisation. The endpoints
return them as they are in `"params"` (`{}` when there are none). The demo seed has no parameters: in the dashboard,
add a parameter with a default value to `prod/billing`, then ask for a new token.

## Run it

The demo of Orgkeep must run: `mvn quarkus:dev` in `orgkeep-dashboard` (Keycloak on 8280, dashboard on 8284), or the
demo compose in [`../docker-compose`](../docker-compose). Accounts: `realm-owner` / `password` in the dashboard, `paul` / `password` for the
tokens.

1. In the dashboard, as `realm-owner`: page of the catalog **prod**, **Generate a secret**: the API introspects with
   the credentials of its catalog (client ID `prod`).
2. Run the API with this secret:

   ```
   CATALOG_CLIENT_SECRET=<the secret> mvn compile exec:java
   ```

   Without the secret, the API starts and accepts only full tokens (a warning says so). The other environment
   variables have the demo as defaults: `KEYCLOAK_ISSUER` (`http://localhost:8280/realms/demo`, the issuer of the
   tokens), `KEYCLOAK_URL` (the realm as the API reaches it, for its keys and the introspection: the issuer by
   default, an internal URL in Docker), `CATALOG` (`prod`), `PORT` (`8291`).
3. Requests 1 and 2 of [`greetings.http`](greetings.http): a full token, `"verification": "jwt (offline)"`.
4. In the dashboard, **Configuration** page, tab **Tokens**, turn on **Lightweight tokens**. Requests 1 and 2 again, with a new token:
   `"verification": "introspection"`, the same rights, a smaller header.

In the demo compose, the API already runs on 8291, with the secret the demo sets on the catalog `prod`
(`prod-demo-secret`): skip steps 1 and 2. To build its image alone: `docker build -t ghcr.io/orgkeep/greetings-api-vertx .`

## Code

- [`TokenVerifier`](src/main/java/org/orgkeep/demo/greetings/TokenVerifier.java): the choice by the marker, the two
  providers, the cache.
- [`Claims`](src/main/java/org/orgkeep/demo/greetings/Claims.java): the conversion of the verified claims for the
  library, which does the rest (features, pools, parameters, counters).
- [`GreetingsApi`](src/main/java/org/orgkeep/demo/greetings/GreetingsApi.java): the main class, the router,
  `GET /greetings` and the two counted endpoints. The claims come from the attributes of the user (`accessToken`) offline, from its principal (the
  answer of the introspection) otherwise.
