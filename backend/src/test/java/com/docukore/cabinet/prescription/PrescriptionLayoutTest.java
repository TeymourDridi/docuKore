package com.docukore.cabinet.prescription;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises backward-compatible paper geometry and safe style extensions. */
class PrescriptionLayoutTest
{
    /** Existing typography shared by fixtures. */
    private static final String STYLE = """
        {"font":"sans","size":12,"align":"left","spacing":1}
        """.strip();

    @Test
    void reopensLegacyWithoutIntroducingOptionalFields()
    {
        String json = layout("", "{\"y\":46,\"style\":" + STYLE + "}");
        assertEquals(json, PrescriptionLayout.fromStorage(json).toStorage());
    }

    @Test
    void acceptsEveryElementTypeAcrossFullPrintablePageAndRoundTripsExtensions()
    {
        for (String type : new String[]{"text", "doctor", "date", "serial", "hline", "vline", "rectangle", "ellipse"})
        {
            String element = element(type, 139, 201, 1, 1);
            String date = "{\"y\":190,\"x\":8,\"width\":132,\"height\":12,\"direction\":\"rtl\",\"style\":"
                + STYLE + "}";
            var parsed = PrescriptionLayout.fromStorage(layout(element, date));
            assertEquals(parsed, PrescriptionLayout.fromStorage(parsed.toStorage()));
            assertTrue(parsed.toStorage().contains("\"type\":\"" + type + "\""));
        }
    }

    @Test
    void validatesOptionalValuesAndRejectsClippedGeometry()
    {
        String valid = layout(element("serial", 8, 8, 132, 194), "{\"y\":46,\"style\":" + STYLE + "}");
        for (String invalid : new String[]{valid.replace("\"width\":132", "\"width\":132.01"),
            valid.replace("\"height\":194", "\"height\":194.01"),
            valid.replace("\"height\":194", "\"height\":0"), valid.replace("\"serial\"", "\"html\""),
            valid.replace("\"rtl\"", "\"inherit\""), valid.replace("#aAbB00", "url(private)"),
            valid.replace("\"bold\":true", "\"bold\":1"), valid.replace("\"lineWidth\":0.5", "\"lineWidth\":0"),
            valid.replace("\"mono\"", "\"external-font\"")})
        {
            assertThrows(PrescriptionLayout.InvalidInput.class, () -> PrescriptionLayout.fromStorage(invalid));
        }
    }

    @Test
    void preservesLegacyFontsAndConstructorSignaturesWithoutAddingNullFields()
    {
        for (String font : new String[]{"sans", "serif", "mono"})
        {
            var style = new PrescriptionLayout.PaperStyle(font, BigDecimal.valueOf(12), "left", BigDecimal.ONE);
            var extendedStyle = new PrescriptionLayout.PaperStyle(font, BigDecimal.valueOf(12), "left",
                BigDecimal.ONE, null, null, null, null, null);
            var date = new PrescriptionLayout.DateSlot(BigDecimal.valueOf(46), style);
            var extendedDate = new PrescriptionLayout.DateSlot(BigDecimal.valueOf(46), style,
                null, null, null, null);
            assertEquals(style, extendedStyle);
            assertEquals(date, extendedDate);
            assertNull(style.latinFont());
            assertNull(style.arabicFont());
            assertNull(date.enabled());
            assertNull(date.text());
            String json = layout("", "{\"y\":46,\"style\":" + STYLE + "}")
                .replace("\"sans\"", "\"" + font + "\"");
            assertEquals(json, new PrescriptionLayout(List.of(), date, style).toStorage());
            assertEquals(json, PrescriptionLayout.fromStorage(json).toStorage());
        }
    }

    @Test
    void roundTripsEveryAllowlistedScriptFontOnElementDateAndBodyStyles()
    {
        for (String latin : new String[]{"arial", "times-new-roman", "calibri", "georgia", "verdana", "tahoma",
            "noto-sans", "noto-serif"})
        {
            for (String arabic : new String[]{"arial", "tahoma", "traditional-arabic", "noto-naskh-arabic",
                "noto-sans-arabic", "amiri"})
            {
                String fonts = ",\"latinFont\":\"" + latin + "\",\"arabicFont\":\"" + arabic + "\"";
                String json = layout(element("text", 8, 8, 100, 10)
                    .replace("\"font\":\"mono\"", "\"font\":\"mono\"" + fonts),
                    "{\"y\":46,\"style\":" + STYLE + "}")
                    .replace(STYLE, STYLE.replace("\"font\":\"sans\"", "\"font\":\"sans\"" + fonts));
                var parsed = PrescriptionLayout.fromStorage(json);
                for (var style : List.of(parsed.elements().getFirst().style(), parsed.dateSlot().style(),
                    parsed.bodyStyle()))
                {
                    assertEquals(latin, style.latinFont());
                    assertEquals(arabic, style.arabicFont());
                }
                assertEquals("mono", parsed.elements().getFirst().style().font());
                assertEquals(parsed, PrescriptionLayout.fromStorage(parsed.toStorage()));
            }
        }
    }

    @Test
    void allowsEachScriptFontToBeSpecifiedIndependently()
    {
        for (String field : new String[]{"latinFont", "arabicFont"})
        {
            String json = layout("", "{\"y\":46,\"style\":" + STYLE + "}")
                .replace("\"font\":\"sans\"", "\"font\":\"sans\",\"" + field + "\":\"arial\"");
            var parsed = PrescriptionLayout.fromStorage(json);
            assertEquals("arial", field.equals("latinFont")
                ? parsed.bodyStyle().latinFont() : parsed.bodyStyle().arabicFont());
            assertNull(field.equals("latinFont") ? parsed.bodyStyle().arabicFont() : parsed.bodyStyle().latinFont());
            assertEquals(parsed, PrescriptionLayout.fromStorage(parsed.toStorage()));
        }
    }

    @Test
    void rejectsInvalidScriptFontIdentifiersAndTypes()
    {
        for (String field : new String[]{"latinFont", "arabicFont"})
        {
            for (String value : new String[]{"\"sans\"", "\"Arial\"", "\"arial, serif\"", "\"url(private)\"",
                "\"arial; color:red\"", "\"unknown\"", "\"\"", "null", "12", "true", "[]", "{}"})
            {
                String json = layout("", "{\"y\":46,\"style\":" + STYLE + "}")
                    .replace("\"font\":\"sans\"", "\"font\":\"sans\",\"" + field + "\":" + value);
                assertThrows(PrescriptionLayout.InvalidInput.class, () -> PrescriptionLayout.fromStorage(json));
            }
        }
        for (String fields : new String[]{"\"latinFont\":\"amiri\"", "\"arabicFont\":\"calibri\""})
        {
            String json = layout("", "{\"y\":46,\"style\":" + STYLE + "}")
                .replace("\"font\":\"sans\"", "\"font\":\"sans\"," + fields);
            assertThrows(PrescriptionLayout.InvalidInput.class, () -> PrescriptionLayout.fromStorage(json));
        }
    }

    @Test
    void roundTripsEnabledAndDisabledDatesWithLiteralPrefixes()
    {
        for (boolean enabled : new boolean[]{true, false})
        {
            for (String prefix : new String[]{"", "Date : موعد <b> & {date}", "x".repeat(1000)})
            {
                String json = layout("", "{\"y\":46,\"style\":" + STYLE + ",\"enabled\":" + enabled
                    + ",\"text\":\"" + prefix + "\"}");
                var parsed = PrescriptionLayout.fromStorage(json);
                assertEquals(Boolean.valueOf(enabled), parsed.dateSlot().enabled());
                assertEquals(prefix, parsed.dateSlot().text());
                assertEquals(json, parsed.toStorage());
                assertEquals(parsed, PrescriptionLayout.fromStorage(parsed.toStorage()));
            }
        }
    }

    @Test
    void allowsDateEnabledAndPrefixToBeSpecifiedIndependently()
    {
        String prefixOnly = layout("", "{\"y\":46,\"style\":" + STYLE + ",\"text\":\"Le : \"}");
        var prefixed = PrescriptionLayout.fromStorage(prefixOnly);
        assertNull(prefixed.dateSlot().enabled());
        assertEquals("Le : ", prefixed.dateSlot().text());
        assertEquals(prefixOnly, prefixed.toStorage());
        String disabledOnly = layout("", "{\"y\":46,\"style\":" + STYLE + ",\"enabled\":false}");
        var disabled = PrescriptionLayout.fromStorage(disabledOnly);
        assertEquals(Boolean.FALSE, disabled.dateSlot().enabled());
        assertNull(disabled.dateSlot().text());
        assertEquals(disabledOnly, disabled.toStorage());
    }

    @Test
    void rejectsInvalidDateEnabledAndPrefixValues()
    {
        for (String fields : new String[]{"\"enabled\":null", "\"enabled\":\"false\"", "\"enabled\":0",
            "\"enabled\":{}", "\"text\":null", "\"text\":true", "\"text\":100", "\"text\":[]",
            "\"text\":\"" + "x".repeat(1001) + "\"", "\"text\":\"\\u0000\"", "\"text\":\"\\uD800\""})
        {
            String json = layout("", "{\"y\":46,\"style\":" + STYLE + "," + fields + "}");
            assertThrows(PrescriptionLayout.InvalidInput.class, () -> PrescriptionLayout.fromStorage(json));
        }
    }

    @Test
    void roundTripsAuthoredDateTemplateWithoutAddingItToLegacyElements()
    {
        String date = "{\"y\":46,\"style\":" + STYLE + "}";
        String legacy = element("date", 44, 46, 60, 7).replace("\"text\":\"\"", "\"text\":\"Tunis, le ..-..-....\"");
        String template = legacy.substring(0, legacy.length() - 1) + ",\"dateTemplate\":true}";
        var parsed = PrescriptionLayout.fromStorage(layout(template, date));
        assertEquals("Tunis, le ..-..-....", parsed.elements().getFirst().text());
        assertTrue(parsed.toStorage().contains("\"dateTemplate\":true"));
        assertEquals(parsed, PrescriptionLayout.fromStorage(parsed.toStorage()));
        var legacyParsed = PrescriptionLayout.fromStorage(layout(legacy, date));
        assertFalse(legacyParsed.toStorage().contains("dateTemplate"));
    }

    @Test
    void rejectsInvalidDateTemplateValuesAndNonDateElements()
    {
        String date = "{\"y\":46,\"style\":" + STYLE + "}";
        for (String fields : new String[]{"\"type\":\"date\",\"dateTemplate\":\"true\"",
            "\"type\":\"date\",\"dateTemplate\":null", "\"type\":\"text\",\"dateTemplate\":true"})
        {
            String invalid = element("date", 44, 46, 60, 7).replace("\"type\":\"date\"", fields);
            assertThrows(PrescriptionLayout.InvalidInput.class,
                () -> PrescriptionLayout.fromStorage(layout(invalid, date)));
        }
    }

    private static String element(String type, int x, int y, int width, int height)
    {
        return "{\"id\":\"one\",\"text\":\"\",\"language\":\"fr\",\"type\":\"" + type
            + "\",\"x\":" + x + ",\"y\":" + y + ",\"width\":" + width + ",\"height\":" + height
            + ",\"direction\":\"rtl\",\"style\":{\"font\":\"mono\",\"size\":12,\"align\":\"left\","
            + "\"spacing\":1,\"bold\":true,\"italic\":false,\"color\":\"#aAbB00\","
            + "\"backgroundColor\":\"#ffffff\",\"lineWidth\":0.5}}";
    }

    private static String layout(String elements, String date)
    {
        return "{\"elements\":[" + elements + "],\"dateSlot\":" + date + ",\"bodyStyle\":" + STYLE + "}";
    }
}
