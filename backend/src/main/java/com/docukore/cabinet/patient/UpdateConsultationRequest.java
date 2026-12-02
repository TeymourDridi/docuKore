package com.docukore.cabinet.patient;

import com.fasterxml.jackson.annotation.JsonCreator;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Presence-aware consultation PATCH document; identifiers and record timestamps are not editable.
 *
 * @param fields the supplied JSON properties, including explicit null values
 */
public record UpdateConsultationRequest(Map<String, Object> fields)
{
    /** Only these two properties can be supplied, even with null values. */
    private static final Set<String> EDITABLE = Set.of("consultationDate", "note");
    /** Same valid text as for consultation creation. */
    private static final Pattern NOTE_TEXT = Pattern.compile(CreateConsultationRequest.NOTE_TEXT);

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    public UpdateConsultationRequest
    {
        fields = Collections.unmodifiableMap(new LinkedHashMap<>(fields));
    }

    void requireEditableFields()
    {
        if (!EDITABLE.containsAll(fields.keySet()))
        {
            throw new PatientCreationService.InvalidInput(null);
        }
    }

    boolean has(String field)
    {
        return fields.containsKey(field);
    }

    String consultationDate()
    {
        String date = text("consultationDate");
        return date == null ? null : date.strip();
    }

    String note()
    {
        String note = CreateConsultationRequest.normalizeNote(text("note"));
        if (note != null && (note.length() > CreateConsultationRequest.MAX_NOTE_LENGTH
            || !NOTE_TEXT.matcher(note).matches()))
        {
            throw new PatientCreationService.InvalidInput("note");
        }
        return note;
    }

    private String text(String field)
    {
        Object value = fields.get(field);
        if (value != null && !(value instanceof String))
        {
            throw new PatientCreationService.InvalidInput(field);
        }
        return (String) value;
    }

    @Override
    public String toString()
    {
        return "UpdateConsultationRequest[redacted]";
    }
}
