package org.orgkeep.demo.greetings;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;
import org.orgkeep.token.OrgkeepToken;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClaimsTest {

    @Test
    void toJavaConvertsNestedObjectsAndArrays() {
        JsonObject quota = new JsonObject().put("quotas", new JsonArray()
                .add(new JsonObject().put("pool", "/").put("quota", 200).put("cycle", "daily")));

        Object converted = Claims.toJava(quota);

        assertEquals(Map.of("quotas", List.of(Map.of("pool", "/", "quota", 200, "cycle", "daily"))), converted);
    }

    @Test
    void toJavaLeavesPlainValues() {
        assertEquals("text", Claims.toJava("text"));
        assertEquals(null, Claims.toJava(null));
    }

    @Test
    void theLibraryReadsTheConvertedClaims() {
        JsonObject claims = new JsonObject()
                .put("organization", new JsonArray().add("acme"))
                .put("resource_access", new JsonObject()
                        .put("prod", new JsonObject().put("roles", new JsonArray().add("billing:search"))))
                .put("prod.billing.search", new JsonObject().put("quotas", new JsonArray()
                        .add(new JsonObject().put("pool", "/").put("quota", 200).put("limit", "hard")
                                .put("cycle", "daily"))));

        OrgkeepToken token = Claims.token(claims);

        assertEquals(Optional.of("acme"), token.organisation());
        assertTrue(token.catalog("prod").hasFeature("billing:search"));
        assertFalse(token.catalog("prod").hasFeature("shop:search"));
        assertEquals(1, token.catalog("prod").pools("billing", "search").pools().size());
    }
}
