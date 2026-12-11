package org.orgkeep.demo.greetings;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.orgkeep.token.OrgkeepToken;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The bridge between Vert.x JSON and the library orgkeep-token, which reads plain Java (no Vert.x module: this is the
 * few lines a Vert.x API writes itself). The claims are the ones TokenVerifier verified (the JWT or the introspection
 * answer, both a JsonObject).
 */
public final class Claims {
    private Claims() {
    }

    /** The token to read the features, pools, parameters and organisation from. */
    @SuppressWarnings("unchecked")
    public static OrgkeepToken token(JsonObject claims) {
        return OrgkeepToken.of((Map<String, Object>) toJava(claims));
    }

    /**
     * Deep conversion of Vert.x JSON types to plain Java ({@code JsonObject} to Map, {@code JsonArray} to List), the
     * input of the library, which has no Vert.x dependency.
     */
    public static Object toJava(Object value) {
        if (value instanceof JsonObject object) {
            Map<String, Object> map = new LinkedHashMap<>();
            object.forEach(entry -> map.put(entry.getKey(), toJava(entry.getValue())));
            return map;
        }
        if (value instanceof JsonArray array) {
            List<Object> list = new ArrayList<>();
            array.forEach(item -> list.add(toJava(item)));
            return list;
        }
        return value;
    }
}
