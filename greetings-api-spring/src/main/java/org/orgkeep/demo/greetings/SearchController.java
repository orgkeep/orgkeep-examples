package org.orgkeep.demo.greetings;

import org.orgkeep.token.OrgkeepToken;
import org.orgkeep.token.quota.Consumption;
import org.orgkeep.token.quota.QuotaCounter;
import org.orgkeep.token.spring.RequiresFeature;
import org.orgkeep.token.spring.SpringOrgkeepTokens;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Two endpoints protected by a feature of the catalog, and counted against its quota pools.
 * <p>
 * Order of the checks: token (401, the security filter), feature role (403, @RequiresFeature), organisation claim (403),
 * counters (429), then the work. The call is counted before the work; a failure after counting is not refunded.
 */
@RestController
public class SearchController {
    private final String catalog;
    private final QuotaCounter quotas;

    public SearchController(@Value("${orgkeep.token.catalog}") String catalog, QuotaCounter quotas) {
        this.catalog = catalog;
        this.quotas = quotas;
    }

    @GetMapping("/billing/search")
    @RequiresFeature("billing:search")
    ResponseEntity<Map<String, Object>> billingSearch(OrgkeepToken token, Authentication authentication) {
        return count("billing", "search", token, authentication);
    }

    @GetMapping("/shop/search")
    @RequiresFeature("shop:search")
    ResponseEntity<Map<String, Object>> shopSearch(OrgkeepToken token, Authentication authentication) {
        return count("shop", "search", token, authentication);
    }

    private ResponseEntity<Map<String, Object>> count(String product, String feature, OrgkeepToken token,
                                                      Authentication authentication) {
        String featureName = product + ":" + feature;

        // the organisation of the counters comes from the verified claims, never from the request; the catalog, the
        // product and the feature are constants. The library checks every pool and counts them all, or none
        Consumption consumption = quotas.consume(token, catalog, product, feature);
        switch (consumption.outcome()) {
            case NO_ORGANISATION:
                return ResponseEntity.status(403).body(Map.of("error", "no_organisation"));
            case QUOTA_EXCEEDED:
                Map<String, Object> refused = new LinkedHashMap<>();
                refused.put("error", "quota_exceeded");
                refused.put("feature", featureName);
                refused.put("organisation", consumption.organisation());
                refused.put("fullPools", consumption.fullPools());
                refused.put("pools", consumption.pools());
                return ResponseEntity.status(429)
                        .header(HttpHeaders.RETRY_AFTER, String.valueOf(consumption.retryAfterSeconds()))
                        .body(refused);
            case UNREADABLE_POOL:
                // orgkeep.token.quota.skipped-pools=refuse: the quota information of the token is unusable, and
                // retrying will not help
                Map<String, Object> unreadable = new LinkedHashMap<>();
                unreadable.put("error", "unreadable_pool");
                unreadable.put("skipped", consumption.skipped());
                return ResponseEntity.status(403).body(unreadable);
            default:
                // fail closed: anything the library does not allow is refused, even an outcome added later
                if (!consumption.allowed()) {
                    return ResponseEntity.status(403).body(Map.of("error", "not_allowed"));
                }
        }

        // the work: the parameters of the product, the same for the whole organisation
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("feature", featureName);
        body.put("organisation", consumption.organisation());
        body.put("verification", SpringOrgkeepTokens.introspected(authentication) ? "introspection" : "jwt (offline)");
        body.put("params", token.catalog(catalog).params(product));
        body.put("pools", consumption.pools());
        body.put("skipped", consumption.skipped());
        return ResponseEntity.ok(body);
    }
}
