package org.orgkeep.demo.greetings;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.orgkeep.token.OrgkeepToken;
import org.orgkeep.token.quarkus.CurrentOrgkeepToken;
import org.orgkeep.token.quarkus.RequiresFeature;
import org.orgkeep.token.quota.Consumption;
import org.orgkeep.token.quota.QuotaCounter;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Two endpoints protected by a feature of the catalog, and counted against its quota pools.
 * <p>
 * Order of the checks: token (401, Quarkus OIDC), feature role (403, {@code @RequiresFeature}), organisation claim
 * (403), counters (429), then the work. The call is counted before the work; a failure after counting is not refunded.
 */
@Path("/")
@Produces(MediaType.APPLICATION_JSON)
public class SearchResource {
    private final String catalog;
    private final CurrentOrgkeepToken currentToken;
    private final QuotaCounter quotas;

    public SearchResource(@ConfigProperty(name = "orgkeep.token.catalog") String catalog,
                          CurrentOrgkeepToken currentToken, QuotaCounter quotas) {
        this.catalog = catalog;
        this.currentToken = currentToken;
        this.quotas = quotas;
    }

    /** Protected by the feature billing:search. */
    @GET
    @Path("/billing/search")
    @RequiresFeature("billing:search")
    public Response billingSearch() {
        return count("billing", "search");
    }

    /** Protected by the feature shop:search. */
    @GET
    @Path("/shop/search")
    @RequiresFeature("shop:search")
    public Response shopSearch() {
        return count("shop", "search");
    }

    private Response count(String product, String feature) {
        // the claims of the JWT or of the introspection answer, read the same way
        OrgkeepToken token = currentToken.get();
        String featureName = product + ":" + feature;

        // the organisation of the counters comes from the verified claims, never from the request; the catalog, the
        // product and the feature are constants. The library checks every pool and counts them all, or none
        Consumption consumption = quotas.consume(token, catalog, product, feature);
        switch (consumption.outcome()) {
            case NO_ORGANISATION:
                return Response.status(403).entity(Map.of("error", "no_organisation")).build();
            case QUOTA_EXCEEDED:
                Map<String, Object> refused = new LinkedHashMap<>();
                refused.put("error", "quota_exceeded");
                refused.put("feature", featureName);
                refused.put("organisation", consumption.organisation());
                refused.put("fullPools", consumption.fullPools());
                refused.put("pools", consumption.pools());
                return Response.status(429)
                        .header("Retry-After", String.valueOf(consumption.retryAfterSeconds()))
                        .entity(refused).build();
            case UNREADABLE_POOL:
                // orgkeep.token.quota.skipped-pools=refuse: the quota information of the token is unusable, and
                // retrying will not help
                Map<String, Object> unreadable = new LinkedHashMap<>();
                unreadable.put("error", "unreadable_pool");
                unreadable.put("skipped", consumption.skipped());
                return Response.status(403).entity(unreadable).build();
            default:
                // fail closed: anything the library does not allow is refused, even an outcome added later
                if (!consumption.allowed()) {
                    return Response.status(403).entity(Map.of("error", "not_allowed")).build();
                }
        }

        // the work: the parameters of the product, the same for the whole organisation
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("feature", featureName);
        body.put("organisation", consumption.organisation());
        body.put("verification", currentToken.introspected() ? "introspection" : "jwt (offline)");
        body.put("params", token.catalog(catalog).params(product));
        body.put("pools", consumption.pools());
        body.put("skipped", consumption.skipped());
        return Response.ok(body).build();
    }
}
