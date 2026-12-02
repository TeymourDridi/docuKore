package com.docukore.cabinet.appointment;

import java.time.DateTimeException;
import java.time.ZoneOffset;

/** Strict shared validation primitives for appointment request boundaries. */
final class AppointmentInput
{
    private AppointmentInput()
    {
        // Stateless request validation only.
    }

    /**
     * Require optional text to contain valid Unicode scalar values and fit the public code-point limit.
     *
     * @param value supplied optional text
     * @param maximum maximum Unicode code points
     * @return the unchanged text, or null
     */
    static String text(String value, int maximum)
    {
        if (value == null)
        {
            return null;
        }
        int points = 0;
        for (int index = 0; index < value.length(); index++)
        {
            char current = value.charAt(index);
            if (current == '\u0000')
            {
                throw new AppointmentService.InvalidInput();
            }
            if (Character.isHighSurrogate(current))
            {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1)))
                {
                    throw new AppointmentService.InvalidInput();
                }
                index++;
            } else if (Character.isLowSurrogate(current))
            {
                throw new AppointmentService.InvalidInput();
            }
            points++;
            if (points > maximum)
            {
                throw new AppointmentService.InvalidInput();
            }
        }
        return value;
    }

    /**
     * Require a JSON integral value in the appointment duration range.
     *
     * @param value supplied JSON number
     * @return the validated duration in minutes
     */
    static int requireDuration(Object value)
    {
        if (!(value instanceof Integer) && !(value instanceof Long))
        {
            throw new AppointmentService.InvalidInput();
        }
        long minutes = ((Number) value).longValue();
        if (minutes < 5 || minutes > 240 || minutes % 5 != 0)
        {
            throw new AppointmentService.InvalidInput();
        }
        return (int) minutes;
    }

    /**
     * Require a positive JSON integral optimistic-lock version.
     *
     * @param value supplied JSON number
     * @return the validated version
     */
    static long requireVersion(Object value)
    {
        if (!(value instanceof Integer) && !(value instanceof Long))
        {
            throw new AppointmentService.InvalidInput();
        }
        long version = ((Number) value).longValue();
        if (version < 1)
        {
            throw new AppointmentService.InvalidInput();
        }
        return version;
    }

    /**
     * Require a nullable JSON string without scalar coercion.
     *
     * @param value supplied JSON value
     * @return the nullable string value
     */
    static String string(Object value)
    {
        if (value == null)
        {
            return null;
        }
        if (!(value instanceof String text))
        {
            throw new AppointmentService.InvalidInput();
        }
        return text;
    }

    /**
     * Require a non-null UUID in canonical JSON string form.
     *
     * @param value supplied JSON value
     * @return parsed UUID
     */
    static java.util.UUID uuid(Object value)
    {
        String text = string(value);
        if (text == null || !text.matches(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
        {
            throw new AppointmentService.InvalidInput();
        }
        try
        {
            return java.util.UUID.fromString(text);
        } catch (IllegalArgumentException failure)
        {
            throw new AppointmentService.InvalidInput();
        }
    }

    /**
     * Validate the exact minute-precision local wall-time format and calendar value.
     *
     * @param value supplied local start
     */
    static void localStart(String value)
    {
        text(value, 16);
        try
        {
            AgendaTime.resolve(value, null, "UTC", 5);
        } catch (IllegalArgumentException failure)
        {
            throw new AppointmentService.InvalidInput();
        }
    }

    /**
     * Validate a syntactically valid explicit UTC offset; zone-specific rules are checked by AgendaTime.
     *
     * @param value supplied offset
     */
    static void utcOffset(String value)
    {
        text(value, 9);
        if (value == null)
        {
            return;
        }
        try
        {
            ZoneOffset.of(value);
        } catch (DateTimeException failure)
        {
            throw new AppointmentService.InvalidInput();
        }
    }
}
