package com.docukore.support;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/** Verify per-request wire identifiers before comparing the complete stable business error across requests. */
public final class HttpErrorContract
{
    private HttpErrorContract()
    {
    }

    /**
     * Keep every business field (including any unexpected fields) in privacy and anti-enumeration assertions.
     *
     * @param response original HTTP response carrying the public request reference
     * @param body parsed, unmodified wire envelope
     * @return independent copy without only the two verified per-request identifiers
     */
    public static ObjectNode businessFields(HttpResponse<String> response, JsonNode body)
    {
        ObjectNode object = assertInstanceOf(ObjectNode.class, body);
        String id = response.headers().firstValue("X-Request-ID").orElseThrow();
        assertEquals(id, UUID.fromString(id).toString());
        assertEquals(id, object.path("requestId").asString());
        assertEquals(id, object.path("correlationId").asString());
        return object.deepCopy().without(List.of("requestId", "correlationId"));
    }
}
