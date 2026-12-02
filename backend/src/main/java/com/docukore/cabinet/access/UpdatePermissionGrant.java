package com.docukore.cabinet.access;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Accepts exactly one boolean property, with no duplicate keys or scalar coercion.
 *
 * @param granted the requested state of the permission addressed by the route
 */
@JsonDeserialize(using = UpdatePermissionGrant.Deserializer.class)
record UpdatePermissionGrant(boolean granted)
{
    /** Validates the token sequence before JSON binding can collapse duplicate keys. */
    static class Deserializer extends ValueDeserializer<UpdatePermissionGrant>
    {
        @Override
        public UpdatePermissionGrant deserialize(JsonParser parser, DeserializationContext context)
        {
            if (parser.currentToken() == JsonToken.START_OBJECT && parser.nextToken() == JsonToken.PROPERTY_NAME
                && "granted".equals(parser.currentName()))
            {
                JsonToken value = parser.nextToken();
                if ((value == JsonToken.VALUE_TRUE || value == JsonToken.VALUE_FALSE)
                    && parser.nextToken() == JsonToken.END_OBJECT)
                {
                    return new UpdatePermissionGrant(value == JsonToken.VALUE_TRUE);
                }
            }
            return context.reportInputMismatch(UpdatePermissionGrant.class, "Expected one boolean granted field.");
        }
    }
}
