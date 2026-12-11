package org.orgkeep.demo.greetings;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.orgkeep.token.OrgkeepToken;
import org.orgkeep.token.quarkus.CurrentOrgkeepToken;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The greetings API: says hello, and what the token gives in the catalog of the API. The same code in both modes:
 * the claims come from the JWT (full token) or from the introspection (lightweight token), read the same way.
 */
@Path("/greetings")
@Produces(MediaType.APPLICATION_JSON)
public class GreetingsResource {
    private final String catalog;
    private final CurrentOrgkeepToken currentToken;

    public GreetingsResource(@ConfigProperty(name = "orgkeep.token.catalog") String catalog,
                             CurrentOrgkeepToken currentToken) {
        this.catalog = catalog;
        this.currentToken = currentToken;
    }

    /**
     * @param verification             how the token was verified: offline (full JWT) or by introspection
     * @param authorizationHeaderBytes the size of the Authorization header of the request: what the token costs on
     *                                 every call, against the limits of the proxies and servers (often 8 KB a header)
     * @param rights                   the roles of the catalog: products, features (product:feature), catalog roles
     * @param quotasAndParams          the claims of the catalog: the quotas and parameters of each product
     *                                 ("prod.billing") and the quotas of each metered feature ("prod.billing.search")
     */
    public record Greeting(String greeting, String verification, int authorizationHeaderBytes, List<String> rights,
                           Map<String, Object> quotasAndParams) { }

    @GET
    public Greeting greet(@HeaderParam("Authorization") String header) {
        OrgkeepToken token = currentToken.get();
        Map<String, Object> claims = token.claims();
        String verification = currentToken.introspected() ? "introspection" : "jwt (offline)";
        return new Greeting("Hello " + claims.get("preferred_username"), verification,
                header == null ? 0 : header.length(), List.copyOf(token.catalog(catalog).roles()),
                catalogClaims(claims));
    }

    /** The flat claims of the catalog, named after it: "prod.billing", "prod.billing.search"... sorted by name. */
    private Map<String, Object> catalogClaims(Map<String, Object> claims) {
        Map<String, Object> catalogClaims = new TreeMap<>();
        claims.forEach((name, value) -> {
            if (name.startsWith(catalog + ".")) {
                catalogClaims.put(name, value);
            }
        });
        return catalogClaims;
    }
}
