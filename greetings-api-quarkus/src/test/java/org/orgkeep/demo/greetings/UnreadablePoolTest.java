package org.orgkeep.demo.greetings;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.ClaimType;
import io.quarkus.test.security.oidc.OidcSecurity;
import org.junit.jupiter.api.Test;
import org.orgkeep.token.quarkus.CatalogRolesAugmentor;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/**
 * With the policy "refuse", a pool the library cannot read (here an unknown cycle) refuses the call: the quota
 * information of the token is unusable, and retrying will not help.
 */
@QuarkusTest
@TestProfile(UnreadablePoolTest.RefuseUnreadablePools.class)
class UnreadablePoolTest {
    public static class RefuseUnreadablePools implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("orgkeep.token.quota.skipped-pools", "refuse");
        }
    }

    private static final String ACCESS = """
            {"prod": {"roles": ["billing:search"]}}""";
    private static final String QUOTAS = """
            {"quotas": [{"pool": "/", "quota": 200, "limit": "hard", "cycle": "hourly"}]}""";

    @Test
    @TestSecurity(user = "paul", augmentors = CatalogRolesAugmentor.class)
    @OidcSecurity(claims = {
            @Claim(key = "resource_access", value = ACCESS, type = ClaimType.JSON_OBJECT),
            @Claim(key = "organization", value = "[\"acme-r\"]", type = ClaimType.JSON_ARRAY),
            @Claim(key = "prod.billing.search", value = QUOTAS, type = ClaimType.JSON_OBJECT)})
    void anUnknownCycleIs403AndNothingIsCounted() {
        given().get("/billing/search").then().statusCode(403)
                .body("error", equalTo("unreadable_pool"))
                .body("skipped", hasSize(1))
                .body("skipped[0].reason", equalTo("UNKNOWN_CYCLE"));
    }
}
