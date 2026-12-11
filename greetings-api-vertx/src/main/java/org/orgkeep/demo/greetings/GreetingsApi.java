package org.orgkeep.demo.greetings;

import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import org.orgkeep.token.OrgkeepToken;
import org.orgkeep.token.quota.Consumption;
import org.orgkeep.token.quota.InMemoryCounterStore;
import org.orgkeep.token.quota.Outcome;
import org.orgkeep.token.quota.PoolUsage;
import org.orgkeep.token.quota.QuotaCounter;
import org.orgkeep.token.quota.SkippedPool;

import java.time.Clock;
import java.util.List;

/**
 * The greetings API of the realm owner, in Vert.x: says hello, and what the token gives in the catalog of the API.
 * Full and lightweight tokens are accepted, chosen token by token (see TokenVerifier).
 * <p>
 * Configured by environment variables, with the demo of Orgkeep as defaults:
 * KEYCLOAK_ISSUER (http://localhost:8280/realms/demo), KEYCLOAK_URL (the realm as this API reaches it, the issuer by
 * default; http://keycloak:8080/realms/demo in the demo compose), CATALOG (prod), CATALOG_CLIENT_SECRET (no default:
 * generated in the dashboard, page of the catalog), PORT (8291).
 */
public class GreetingsApi {
    private static final System.Logger log = System.getLogger(GreetingsApi.class.getName());

    public static void main(String[] args) {
        String issuer = env("KEYCLOAK_ISSUER", "http://localhost:8280/realms/demo");
        String realmUrl = env("KEYCLOAK_URL", issuer);
        String catalog = env("CATALOG", "prod");
        String catalogSecret = env("CATALOG_CLIENT_SECRET", "");
        int port = Integer.parseInt(env("PORT", "8291"));
        if (catalogSecret.isBlank()) {
            log.log(System.Logger.Level.WARNING,
                    "No secret for the catalog {0} (CATALOG_CLIENT_SECRET): the lightweight tokens will be refused", catalog);
        }

        // the counters of the quota pools: the "all" strategy of the library, over an in-memory store (one instance;
        // several instances need a CounterStore over a shared store)
        QuotaCounter counters = new QuotaCounter(new InMemoryCounterStore(), Clock.systemUTC());

        Vertx vertx = Vertx.vertx();
        TokenVerifier.create(vertx, issuer, realmUrl, catalog, catalogSecret)
                .compose(verifier -> {
                    Router router = Router.router(vertx);
                    router.get("/greetings").handler(ctx -> greet(ctx, verifier, catalog));
                    router.get("/billing/search")
                            .handler(ctx -> search(ctx, verifier, counters, catalog, "billing", "search"));
                    router.get("/shop/search")
                            .handler(ctx -> search(ctx, verifier, counters, catalog, "shop", "search"));
                    return vertx.createHttpServer().requestHandler(router).listen(port);
                })
                // String.valueOf: a number would be formatted with a thousands separator (8,291)
                .onSuccess(server -> log.log(System.Logger.Level.INFO, "Greetings API on port {0}",
                        String.valueOf(server.actualPort())))
                .onFailure(e -> {
                    // e.g. Keycloak not reachable: the discovery fails
                    log.log(System.Logger.Level.ERROR, "Could not start the greetings API", e);
                    vertx.close();
                });
    }

    /**
     * Answers how the token was verified, the size of the Authorization header (what the token costs on every call,
     * against the limits of the proxies and servers, often 8 KB a header), the roles of the catalog and its claims.
     */
    private static void greet(RoutingContext ctx, TokenVerifier verifier, String catalog) {
        String header = ctx.request().getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            ctx.response().setStatusCode(401).putHeader("WWW-Authenticate", "Bearer").end();
            return;
        }
        verifier.verify(header.substring("Bearer ".length()))
                .onSuccess(verified -> {
                    JsonObject claims = verified.claims();
                    OrgkeepToken token = Claims.token(claims);
                    ctx.json(new JsonObject()
                            .put("greeting", "Hello " + claims.getString("preferred_username"))
                            .put("verification", verified.verification())
                            .put("authorizationHeaderBytes", header.length())
                            .put("rights", new JsonArray(List.copyOf(token.catalog(catalog).roles())))
                            .put("quotasAndParams", catalogClaims(claims, catalog)));
                })
                .onFailure(e -> {
                    log.log(System.Logger.Level.INFO, "Token refused: {0}", e.getMessage());
                    ctx.response().setStatusCode(401)
                            .putHeader("WWW-Authenticate", "Bearer error=\"invalid_token\"").end();
                });
    }

    /**
     * An endpoint protected by the feature {@code product:feature} and counted against its quota pools.
     * Order of the checks: token (401), feature role (403), organisation claim (403), counters (429), then the work.
     * The call is counted before the work; a failure after counting is not refunded.
     */
    private static void search(RoutingContext ctx, TokenVerifier verifier, QuotaCounter counters, String catalog,
                               String product, String feature) {
        String header = ctx.request().getHeader("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            ctx.response().setStatusCode(401).putHeader("WWW-Authenticate", "Bearer").end();
            return;
        }
        String featureName = product + ":" + feature;
        verifier.verify(header.substring("Bearer ".length()))
                .onSuccess(verified -> {
                    OrgkeepToken token = Claims.token(verified.claims());
                    if (!token.catalog(catalog).hasFeature(product, feature)) {
                        ctx.response().setStatusCode(403).end();
                        return;
                    }
                    // the organisation of the counters comes from the verified claims, never from the request;
                    // catalog, product and feature are constants. Short and never blocking on I/O: acceptable on the
                    // event loop
                    Consumption consumption = counters.consume(token, catalog, product, feature);
                    if (consumption.outcome() == Outcome.NO_ORGANISATION) {
                        ctx.response().setStatusCode(403).putHeader("Content-Type", "application/json")
                                .end(new JsonObject().put("error", "no_organisation").encode());
                        return;
                    }
                    if (consumption.outcome() == Outcome.UNREADABLE_POOL) {
                        // the quota information of the token is unusable (SkippedPools.REFUSE), and retrying will
                        // not help
                        ctx.response().setStatusCode(403);
                        ctx.json(new JsonObject()
                                .put("error", "unreadable_pool")
                                .put("skipped", skippedToJson(consumption.skipped())));
                        return;
                    }
                    if (consumption.outcome() != Outcome.QUOTA_EXCEEDED && !consumption.allowed()) {
                        // fail closed: anything the library does not allow is refused, even an outcome added later
                        ctx.response().setStatusCode(403).end();
                        return;
                    }
                    if (!consumption.allowed()) {
                        ctx.response().setStatusCode(429)
                                .putHeader("Retry-After", String.valueOf(consumption.retryAfterSeconds()));
                        ctx.json(new JsonObject()
                                .put("error", "quota_exceeded")
                                .put("feature", featureName)
                                .put("organisation", consumption.organisation())
                                .put("fullPools", new JsonArray(consumption.fullPools()))
                                .put("pools", usagesToJson(consumption.pools())));
                        return;
                    }

                    // the work: the parameters of the product, the same for the whole organisation
                    ctx.json(new JsonObject()
                            .put("feature", featureName)
                            .put("organisation", consumption.organisation())
                            .put("verification", verified.verification())
                            .put("params", new JsonObject(token.catalog(catalog).params(product)))
                            .put("pools", usagesToJson(consumption.pools()))
                            .put("skipped", skippedToJson(consumption.skipped())));
                })
                .onFailure(e -> {
                    log.log(System.Logger.Level.INFO, "Token refused: {0}", e.getMessage());
                    ctx.response().setStatusCode(401)
                            .putHeader("WWW-Authenticate", "Bearer error=\"invalid_token\"").end();
                });
    }

    private static JsonArray usagesToJson(List<PoolUsage> usages) {
        JsonArray array = new JsonArray();
        usages.forEach(usage -> array.add(new JsonObject()
                .put("pool", usage.pool())
                .put("quota", usage.quota())
                .put("limit", usage.limit())
                .put("cycle", usage.cycle())
                .put("period", usage.period())
                .put("key", usage.key())
                .put("used", usage.used())
                .put("remaining", usage.remaining())
                .put("overage", usage.overage())));
        return array;
    }

    private static JsonArray skippedToJson(List<SkippedPool> skipped) {
        JsonArray array = new JsonArray();
        skipped.forEach(pool -> array.add(new JsonObject().put("pool", pool.pool()).put("reason", pool.reason().name())));
        return array;
    }

    /** The flat claims of the catalog, named after it: "prod.billing", "prod.billing.search"... sorted by name. */
    private static JsonObject catalogClaims(JsonObject claims, String catalog) {
        JsonObject catalogClaims = new JsonObject();
        claims.fieldNames().stream()
                .filter(name -> name.startsWith(catalog + "."))
                .sorted()
                .forEach(name -> catalogClaims.put(name, claims.getValue(name)));
        return catalogClaims;
    }

    private static String env(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }
}
