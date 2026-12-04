package com.docukore.cabinet.patient;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Request-local JSON object with exact decimal values and explicit field presence.
 *
 * @param values raw values for the supplied properties, including explicit nulls
 */
@JsonDeserialize(using = ConsultationRequestFields.Decoder.class)
record ConsultationRequestFields(Map<String, Object> values)
{
    /** PostgreSQL text excludes NUL and cannot store unpaired surrogates. */
    private static final Pattern VALID_TEXT = Pattern.compile("[^\\x00\\p{Cs}]*");
    /** Shared text limit after stripping boundary whitespace, in UTF-16 code units. */
    static final int NARRATIVE_LIMIT = 10_000;

    ConsultationRequestFields
    {
        values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    boolean has(String field)
    {
        return values.containsKey(field);
    }

    void requireEditableFields()
    {
        for (String field : values.keySet())
        {
            if (!Set.of("consultationDate", "note").contains(field)
                && !ConsultationClinicalFields.NAMES.contains(field))
            {
                throw new PatientCreationService.InvalidInput(null);
            }
        }
    }

    String text(String field, int limit)
    {
        Object value = values.get(field);
        if (value == null)
        {
            return null;
        }
        if (!(value instanceof String text))
        {
            throw new PatientCreationService.InvalidInput(field);
        }
        String normalized = text.strip();
        if (normalized.length() > limit || !VALID_TEXT.matcher(normalized).matches())
        {
            throw new PatientCreationService.InvalidInput(field);
        }
        return normalized.isEmpty() ? null : normalized;
    }

    /** Read JSON numbers directly as decimals without configuring the global object mapper. */
    static class Decoder extends ValueDeserializer<ConsultationRequestFields>
    {
        @Override
        public ConsultationRequestFields deserialize(JsonParser parser, DeserializationContext context)
        {
            // A delegating record creator may receive the parser after it has entered the object.
            JsonToken token = parser.currentToken();
            if (token == JsonToken.START_OBJECT)
            {
                token = parser.nextToken();
            }
            Map<String, Object> fields = new LinkedHashMap<>();
            while (token == JsonToken.PROPERTY_NAME)
            {
                String field = parser.currentName();
                Object value = switch (parser.nextToken())
                {
                    case VALUE_NULL -> null;
                    case VALUE_STRING -> parser.getString();
                    case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> parser.getDecimalValue();
                    default -> Boolean.FALSE;
                };
                parser.skipChildren();
                fields.put(field, value);
                token = parser.nextToken();
            }
            if (token != JsonToken.END_OBJECT)
            {
                return context.reportInputMismatch(ConsultationRequestFields.class, "Expected a consultation object.");
            }
            return new ConsultationRequestFields(fields);
        }
    }

    @Override
    public String toString()
    {
        return "ConsultationRequestFields[redacted]";
    }
}
