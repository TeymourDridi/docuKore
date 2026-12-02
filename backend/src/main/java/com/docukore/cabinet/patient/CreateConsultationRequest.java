package com.docukore.cabinet.patient;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Consultation input. Only the route supplies the patient identifier.
 *
 * @param consultationDate a required ISO offset date and time
 * @param note an optional note, stripped at its boundaries and null when blank
 */
public record CreateConsultationRequest(
    @JsonDeserialize(using = CreatePatientRequest.StrictTextDeserializer.class)
    @NotBlank @Size(max = 35) String consultationDate,
    @JsonDeserialize(using = CreatePatientRequest.StrictTextDeserializer.class)
    @Size(max = CreateConsultationRequest.MAX_NOTE_LENGTH)
    @Pattern(regexp = CreateConsultationRequest.NOTE_TEXT) String note)
{
    /** Maximum length after stripping boundary whitespace, measured in UTF-16 code units. */
    static final int MAX_NOTE_LENGTH = 10000;
    /** PostgreSQL text rejects NUL; unpaired UTF-16 surrogates must not be silently replaced. */
    static final String NOTE_TEXT = "[^\\x00\\p{Cs}]*";

    public CreateConsultationRequest
    {
        consultationDate = consultationDate == null ? null : consultationDate.strip();
        note = normalizeNote(note);
    }

    static String normalizeNote(String note)
    {
        return note == null || note.isBlank() ? null : note.strip();
    }

    @JsonAnySetter
    void rejectUnknownProperty(String name, Object value)
    {
        throw new IllegalArgumentException("Unexpected consultation property");
    }

    @Override
    public String toString()
    {
        return "CreateConsultationRequest[redacted]";
    }
}
