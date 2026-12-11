package org.orgkeep.demo.greetings;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.security.TestSecurity;
import io.quarkus.test.security.oidc.Claim;
import io.quarkus.test.security.oidc.ClaimType;
import io.quarkus.test.security.oidc.OidcSecurity;
import org.junit.jupiter.api.Test;
import org.orgkeep.token.quarkus.CatalogRolesAugmentor;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

/**
 * The endpoints with a test identity (@TestSecurity): no Keycloak, the OIDC tenants are disabled in the test profile.
 * The augmentor of the library turns resource_access.prod.roles into the roles of the identity, as it does in
 * production, so it is asked for in each test. The introspection and the choice of the tenant are checked by hand
 * against the demo (see the README).
 * One counter store for all the tests: each test uses its own organisation.
 */
@QuarkusTest
class SearchResourceTest {
    private static final String BILLING_ACCESS = """
            {"prod": {"roles": ["billing:search"]}}""";
    private static final String SHOP_ACCESS = """
            {"prod": {"roles": ["shop:search"]}}""";
    private static final String QUOTAS = """
            {"quotas": [{"pool": "/", "quota": 200, "limit": "hard", "cycle": "daily"},
                        {"pool": "/sales", "quota": 2, "limit": "hard", "cycle": "daily"}]}""";

    @Test
    void noTokenIs401() {
        given().get("/billing/search").then().statusCode(401);
    }

    @Test
    @TestSecurity(user = "paul", augmentors = CatalogRolesAugmentor.class)
    @OidcSecurity(claims = {
            @Claim(key = "resource_access", value = SHOP_ACCESS, type = ClaimType.JSON_OBJECT),
            @Claim(key = "organization", value = "[\"acme-a\"]", type = ClaimType.JSON_ARRAY)})
    void withoutTheFeatureIs403() {
        given().get("/billing/search").then().statusCode(403);
    }

    @Test
    @TestSecurity(user = "paul", augmentors = CatalogRolesAugmentor.class)
    @OidcSecurity(claims = {
            @Claim(key = "resource_access", value = BILLING_ACCESS, type = ClaimType.JSON_OBJECT),
            @Claim(key = "prod.billing.search", value = QUOTAS, type = ClaimType.JSON_OBJECT)})
    void withoutOrganisationIs403() {
        given().get("/billing/search").then().statusCode(403).body("error", equalTo("no_organisation"));
    }

    @Test
    @TestSecurity(user = "paul", augmentors = CatalogRolesAugmentor.class)
    @OidcSecurity(claims = {
            @Claim(key = "resource_access", value = BILLING_ACCESS, type = ClaimType.JSON_OBJECT),
            @Claim(key = "organization", value = "[\"acme-b\"]", type = ClaimType.JSON_ARRAY),
            @Claim(key = "prod.billing.search", value = QUOTAS, type = ClaimType.JSON_OBJECT)})
    void countsThenRefusesWhenATeamPoolIsFull() {
        for (int i = 1; i <= 2; i++) {
            given().get("/billing/search").then().statusCode(200)
                    .body("organisation", equalTo("acme-b"))
                    .body("verification", equalTo("jwt (offline)"))
                    .body("pools", hasSize(2))
                    .body("pools[1].key", equalTo("acme-b/prod/billing/search//sales:" + java.time.LocalDate.now(java.time.ZoneOffset.UTC)))
                    .body("pools[1].used", equalTo(i));
        }
        given().get("/billing/search").then().statusCode(429)
                .header("Retry-After", notNullValue())
                .body("error", equalTo("quota_exceeded"))
                .body("fullPools[0]", equalTo("/sales"))
                .body("pools[0].used", equalTo(2));
    }

    @Test
    @TestSecurity(user = "paul", augmentors = CatalogRolesAugmentor.class)
    @OidcSecurity(claims = {
            @Claim(key = "resource_access", value = BILLING_ACCESS, type = ClaimType.JSON_OBJECT),
            @Claim(key = "organization", value = "[\"acme-c\"]", type = ClaimType.JSON_ARRAY)})
    void aPermissionWithoutQuotaClaimIs200WithNoPools() {
        given().get("/billing/search").then().statusCode(200).body("pools", hasSize(0));
    }
}
