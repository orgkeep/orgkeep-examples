package org.orgkeep.demo.greetings;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * With the policy "refuse", a pool the library cannot read (here an unknown cycle) refuses the call: the quota
 * information of the token is unusable, and retrying will not help. Its own class: the policy is a property of the
 * application context.
 */
@SpringBootTest(properties = "orgkeep.token.quota.skipped-pools=refuse")
class UnreadablePoolTest {
    @Autowired
    private WebApplicationContext context;
    @Autowired
    private FilterChainProxy springSecurityFilterChain;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity(springSecurityFilterChain)).build();
    }

    @Test
    void anUnknownCycleIs403AndNothingIsCounted() throws Exception {
        Map<String, Object> quotas = Map.of("quotas", List.of(
                Map.of("pool", "/", "quota", 200, "limit", "hard", "cycle", "hourly")));

        mvc.perform(get("/billing/search").with(SecurityMockMvcRequestPostProcessors.jwt()
                        .authorities(new SimpleGrantedAuthority("billing:search"))
                        .jwt(jwt -> jwt.claim("organization", List.of("acme-r")).claim("prod.billing.search", quotas))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error", equalTo("unreadable_pool")))
                .andExpect(jsonPath("$.skipped", hasSize(1)))
                .andExpect(jsonPath("$.skipped[0].reason", equalTo("UNKNOWN_CYCLE")));
    }
}
