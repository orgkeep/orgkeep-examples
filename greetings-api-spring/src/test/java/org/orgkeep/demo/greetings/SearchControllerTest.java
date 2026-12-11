package org.orgkeep.demo.greetings;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The endpoints with a test JWT (no Keycloak): the library puts the roles of the catalog in the authorities, counts the
 * calls and fills the OrgkeepToken parameter. The introspection and the choice of the way are checked by hand against
 * the demo (see the README). One counter store for all the tests: each test uses its own organisation.
 */
@SpringBootTest
class SearchControllerTest {
    private static final Map<String, Object> QUOTAS = Map.of("quotas", List.of(
            Map.of("pool", "/", "quota", 200, "limit", "hard", "cycle", "daily"),
            Map.of("pool", "/sales", "quota", 2, "limit", "hard", "cycle", "daily")));

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private FilterChainProxy springSecurityFilterChain;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity(springSecurityFilterChain)).build();
    }

    /** A verified token of Paul: the authority is the role of the catalog, as the library gives it. */
    private static RequestPostProcessor paul(String authority, String organisation, Map<String, Object> quotas) {
        return SecurityMockMvcRequestPostProcessors.jwt()
                .authorities(new SimpleGrantedAuthority(authority))
                .jwt(jwt -> {
                    if (organisation != null) {
                        jwt.claim("organization", List.of(organisation));
                    }
                    if (quotas != null) {
                        jwt.claim("prod.billing.search", quotas);
                    }
                });
    }

    @Test
    void noTokenIs401() throws Exception {
        mvc.perform(get("/billing/search")).andExpect(status().isUnauthorized());
    }

    @Test
    void withoutTheFeatureIs403() throws Exception {
        mvc.perform(get("/billing/search").with(paul("shop:search", "acme-a", null)))
                .andExpect(status().isForbidden());
    }

    @Test
    void withoutOrganisationIs403() throws Exception {
        mvc.perform(get("/billing/search").with(paul("billing:search", null, QUOTAS)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error", equalTo("no_organisation")));
    }

    @Test
    void countsThenRefusesWhenATeamPoolIsFull() throws Exception {
        for (int used = 1; used <= 2; used++) {
            mvc.perform(get("/billing/search").with(paul("billing:search", "acme-b", QUOTAS)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.organisation", equalTo("acme-b")))
                    .andExpect(jsonPath("$.pools", hasSize(2)))
                    .andExpect(jsonPath("$.pools[1].pool", equalTo("/sales")))
                    .andExpect(jsonPath("$.pools[1].used", equalTo(used)));
        }
        mvc.perform(get("/billing/search").with(paul("billing:search", "acme-b", QUOTAS)))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", notNullValue()))
                .andExpect(jsonPath("$.error", equalTo("quota_exceeded")))
                .andExpect(jsonPath("$.fullPools[0]", equalTo("/sales")))
                .andExpect(jsonPath("$.pools[0].used", equalTo(2)));
    }

    @Test
    void aPermissionWithoutQuotaClaimIs200WithNoPools() throws Exception {
        mvc.perform(get("/billing/search").with(paul("billing:search", "acme-c", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.pools", hasSize(0)));
    }
}
