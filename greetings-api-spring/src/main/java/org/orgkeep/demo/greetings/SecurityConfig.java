package org.orgkeep.demo.greetings;

import org.orgkeep.token.spring.LightweightTokenResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Full and lightweight tokens on the same API, chosen token by token: a token marked "lightweight": true (a convention
 * of Orgkeep) is read by introspection, any other one is verified offline as a JWT. What an API needs while the realm
 * owner switches to lightweight tokens, and afterwards: a full token costs no call to Keycloak.
 * <p>
 * All of it is done by the library orgkeep-token-spring (auto-configuration, active because orgkeep.token.catalog is
 * set): the roles of the catalog as authorities, the audience check, the introspection with its cache, and the
 * resolver that picks the way. What remains here is the filter chain, which Spring Boot does not let a library change:
 * the resolver is plugged in with one line.
 */
@Configuration
// for @RequiresFeature on the endpoints, as for any @PreAuthorize
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, LightweightTokenResolver tokenResolver) throws Exception {
        return http
                // an API: every call needs a token, no session, no CSRF (no cookie to protect). The features are
                // checked on the endpoints (@RequiresFeature): 401 without a valid token, 403 without the feature
                .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(csrf -> csrf.disable())
                // the line to add: without it, a lightweight token is refused (401) instead of introspected
                .oauth2ResourceServer(server -> server.authenticationManagerResolver(tokenResolver))
                .build();
    }
}
