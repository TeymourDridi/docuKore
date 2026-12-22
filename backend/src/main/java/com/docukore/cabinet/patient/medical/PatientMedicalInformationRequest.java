package com.docukore.cabinet.patient.medical;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * JSON fields for patient medical information; absent and explicit null values have distinct PATCH semantics.
 *
 * @param fields supplied JSON properties, including explicit null values
 */
public record PatientMedicalInformationRequest(Map<String, Object> fields)
{
    /** Text representable in PostgreSQL, including valid supplementary Unicode characters. */
    private static final Pattern TEXT = Pattern.compile("[^\\x00\\p{Cs}]*");
    /** Date-only input with a supported four-digit year. */
    private static final Pattern DATE = Pattern.compile("(?!0000)[0-9]{4}-[0-9]{2}-[0-9]{2}");
    /** Storage limit shared by both names and the suggestion search. */
    static final int NAME_LIMIT = 255;

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public PatientMedicalInformationRequest
    {
        fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    void requireAllowedFields(Set<String> allowed)
    {
        if (!allowed.containsAll(fields.keySet()))
        {
            throw new InvalidMedicalInformationInput(null);
        }
    }

    boolean has(String field)
    {
        return fields.containsKey(field);
    }

    String name(String field)
    {
        String raw = text(field);
        // Unicode NEXT LINE is not recognized by either Character space predicate.
        if (raw == null || raw.codePoints().allMatch(codePoint ->
            Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint) || codePoint == 0x0085))
        {
            throw new InvalidMedicalInformationInput(field);
        }
        return requireText(raw.strip(), field, NAME_LIMIT);
    }

    String text(String field)
    {
        Object value = fields.get(field);
        if (value == null)
        {
            return null;
        }
        if (!(value instanceof String raw))
        {
            throw new InvalidMedicalInformationInput(field);
        }
        return requireText(raw, field, Integer.MAX_VALUE);
    }

    String shortNote()
    {
        String note = text("note");
        return note == null ? null : requireText(note, "note", 500);
    }

    <E extends Enum<E>> E requiredEnum(String field, Class<E> type)
    {
        String value = text(field);
        if (value != null)
        {
            try
            {
                return Enum.valueOf(type, value);
            } catch (IllegalArgumentException ignored)
            {
                throw new InvalidMedicalInformationInput(field);
            }
        }
        throw new InvalidMedicalInformationInput(field);
    }

    LocalDate onsetDate()
    {
        String value = text("onsetDate");
        if (value == null)
        {
            return null;
        }
        if (!DATE.matcher(value).matches())
        {
            throw new InvalidMedicalInformationInput("onsetDate");
        }
        try
        {
            return LocalDate.parse(value);
        } catch (DateTimeParseException ignored)
        {
            throw new InvalidMedicalInformationInput("onsetDate");
        }
    }

    Boolean active(Boolean current)
    {
        if (!has("isActive"))
        {
            return current;
        }
        if (!(fields.get("isActive") instanceof Boolean active))
        {
            throw new InvalidMedicalInformationInput("isActive");
        }
        // A legacy null reads as inactive; submitting false alone does not change the effective value.
        return active.equals(Boolean.TRUE.equals(current)) ? current : active;
    }

    static String requireText(String value, String field, int limit)
    {
        if (value.codePointCount(0, value.length()) > limit || !TEXT.matcher(value).matches())
        {
            throw new InvalidMedicalInformationInput(field);
        }
        return value;
    }

    @Override
    public String toString()
    {
        return "PatientMedicalInformationRequest[redacted]";
    }
}
