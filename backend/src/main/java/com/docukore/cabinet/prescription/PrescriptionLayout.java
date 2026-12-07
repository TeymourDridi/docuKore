package com.docukore.cabinet.prescription;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reusable A5 design, separate from authored prescriptions and print options.
 *
 * @param elements ordered elements anywhere within the printable page
 * @param dateSlot editable legacy date position and typography
 * @param bodyStyle typography for optional free text
 */
public record PrescriptionLayout(List<Element> elements, DateSlot dateSlot, PaperStyle bodyStyle)
{
    /** Request size including JSON escaping. */
    private static final int MAX_REQUEST_BYTES = 256 * 1024;
    /** Bound independently positioned elements. */
    private static final int MAX_ELEMENTS = 24;
    /** PostgreSQL text cannot contain NUL or unpaired surrogates. */
    private static final Pattern VALID_TEXT = Pattern.compile("[^\\x00\\p{Cs}]*");
    /** CSS-free opaque colors only. */
    private static final Pattern COLOR = Pattern.compile("#[0-9a-fA-F]{6}");
    /** Exact decimal geometry and unambiguous object decoding. */
    private static final JsonMapper JSON = JsonMapper.builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
        .build();

    static PrescriptionLayout read(InputStream body)
    {
        return parse(readObject(body));
    }

    static Object readObject(InputStream body)
    {
        try
        {
            byte[] bytes = body.readNBytes(MAX_REQUEST_BYTES + 1);
            if (bytes.length > MAX_REQUEST_BYTES)
            {
                throw new InvalidInput();
            }
            return JSON.readValue(bytes, Object.class);
        } catch (IOException | RuntimeException ignored)
        {
            throw new InvalidInput();
        }
    }

    static PrescriptionLayout fromStorage(String json)
    {
        return parse(JSON.readValue(json, Object.class));
    }

    String toStorage()
    {
        return JSON.writeValueAsString(this);
    }

    boolean hasSerial()
    {
        return elements.stream().anyMatch(element -> "serial".equals(element.type()));
    }

    private static PrescriptionLayout parse(Object raw)
    {
        var layout = object(raw, Set.of("elements", "dateSlot", "bodyStyle"), Set.of());
        var date = object(layout.get("dateSlot"), Set.of("y", "style"),
            Set.of("x", "width", "height", "direction", "enabled", "text"));
        BigDecimal dateX = optionalNumber(date, "x", 8, 140);
        BigDecimal dateWidth = optionalNumber(date, "width", 1, 132);
        BigDecimal dateHeight = optionalNumber(date, "height", 1, 194);
        PaperStyle dateStyle = style(date.get("style"));
        BigDecimal dateY = number(date.get("y"), 8, 202);
        bounds(or(dateX, 8), dateY, dateWidth == null ? BigDecimal.valueOf(140).subtract(or(dateX, 8)) : dateWidth,
            dateHeight == null ? inferredHeight(dateStyle) : dateHeight);
        DateSlot slot = new DateSlot(dateY, dateStyle, dateX, dateWidth, dateHeight, direction(date),
            optionalBoolean(date, "enabled"), date.containsKey("text") ? text(date.get("text"), 1000) : null);
        if (!(layout.get("elements") instanceof List<?> items) || items.size() > MAX_ELEMENTS)
        {
            throw new InvalidInput();
        }
        List<Element> elements = new ArrayList<>(items.size());
        Set<String> ids = new HashSet<>();
        for (Object item : items)
        {
            var entry = object(item, Set.of("id", "text", "language", "x", "y", "width", "style"),
                Set.of("type", "height", "direction", "dateTemplate"));
            String id = text(entry.get("id"), 64);
            String value = text(entry.get("text"), 1000);
            String language = choice(entry.get("language"), "fr", "ar");
            BigDecimal x = number(entry.get("x"), 8, 140);
            BigDecimal y = number(entry.get("y"), 8, 202);
            BigDecimal width = number(entry.get("width"), 1, 132);
            BigDecimal height = optionalNumber(entry, "height", 1, 194);
            PaperStyle typography = style(entry.get("style"));
            String type = entry.containsKey("type") ? choice(entry.get("type"), "text", "doctor", "date", "serial",
                "hline", "vline", "rectangle", "ellipse") : null;
            Boolean dateTemplate = optionalBoolean(entry, "dateTemplate");
            bounds(x, y, width, height == null ? inferredHeight(typography) : height);
            if (id.isBlank() || !ids.add(id) || (dateTemplate != null && !"date".equals(type)))
            {
                throw new InvalidInput();
            }
            elements.add(new Element(id, value, language, x, y, width, typography, type, height, direction(entry),
                dateTemplate));
        }
        return new PrescriptionLayout(List.copyOf(elements), slot, style(layout.get("bodyStyle")));
    }

    private static BigDecimal or(BigDecimal value, long fallback)
    {
        return value == null ? BigDecimal.valueOf(fallback) : value;
    }

    private static BigDecimal inferredHeight(PaperStyle style)
    {
        return style.size().multiply(style.spacing()).multiply(new BigDecimal("0.352778"));
    }

    private static void bounds(BigDecimal x, BigDecimal y, BigDecimal width, BigDecimal height)
    {
        if (x.add(width).compareTo(BigDecimal.valueOf(140)) > 0
            || y.add(height).compareTo(BigDecimal.valueOf(202)) > 0)
        {
            throw new InvalidInput();
        }
    }

    private static String direction(Map<?, ?> map)
    {
        return map.containsKey("direction") ? choice(map.get("direction"), "ltr", "rtl", "auto") : null;
    }

    private static PaperStyle style(Object value)
    {
        var style = object(value, Set.of("font", "size", "align", "spacing"),
            Set.of("bold", "italic", "color", "backgroundColor", "lineWidth", "latinFont", "arabicFont"));
        BigDecimal lineWidth = optionalNumber(style, "lineWidth", 0, 5);
        if (lineWidth != null && lineWidth.signum() == 0)
        {
            throw new InvalidInput();
        }
        return new PaperStyle(choice(style.get("font"), "sans", "serif", "mono"), number(style.get("size"), 8, 22),
            choice(style.get("align"), "left", "center", "right"), number(style.get("spacing"), 1, 2),
            optionalBoolean(style, "bold"), optionalBoolean(style, "italic"), color(style, "color"),
            color(style, "backgroundColor"), lineWidth,
            style.containsKey("latinFont") ? choice(style.get("latinFont"), "arial", "times-new-roman", "calibri",
                "georgia", "verdana", "tahoma", "noto-sans", "noto-serif") : null,
            style.containsKey("arabicFont") ? choice(style.get("arabicFont"), "arial", "tahoma", "traditional-arabic",
                "noto-naskh-arabic", "noto-sans-arabic", "amiri") : null);
    }

    private static Boolean optionalBoolean(Map<?, ?> map, String key)
    {
        if (!map.containsKey(key))
        {
            return null;
        }
        if (map.get(key) instanceof Boolean value)
        {
            return value;
        }
        throw new InvalidInput();
    }

    private static String color(Map<?, ?> map, String key)
    {
        if (!map.containsKey(key))
        {
            return null;
        }
        if (map.get(key) instanceof String value && COLOR.matcher(value).matches())
        {
            return value;
        }
        throw new InvalidInput();
    }

    private static Map<?, ?> object(Object value, Set<String> required, Set<String> optional)
    {
        if (value instanceof Map<?, ?> map && map.keySet().containsAll(required)
            && map.keySet().stream().allMatch(key -> required.contains(key) || optional.contains(key)))
        {
            return map;
        }
        throw new InvalidInput();
    }

    private static String text(Object value, int limit)
    {
        if (value instanceof String text && text.length() <= limit && VALID_TEXT.matcher(text).matches())
        {
            return text;
        }
        throw new InvalidInput();
    }

    private static String choice(Object value, String... choices)
    {
        for (String choice : choices)
        {
            if (choice.equals(value))
            {
                return choice;
            }
        }
        throw new InvalidInput();
    }

    private static BigDecimal optionalNumber(Map<?, ?> map, String key, long min, long max)
    {
        return map.containsKey(key) ? number(map.get(key), min, max) : null;
    }

    private static BigDecimal number(Object value, long min, long max)
    {
        if (!(value instanceof Number number))
        {
            throw new InvalidInput();
        }
        BigDecimal decimal = number instanceof BigDecimal exact ? exact : new BigDecimal(number.toString());
        if (decimal.compareTo(BigDecimal.valueOf(min)) < 0 || decimal.compareTo(BigDecimal.valueOf(max)) > 0)
        {
            throw new InvalidInput();
        }
        return decimal;
    }

    @Override
    public String toString()
    {
        return "PrescriptionLayout[redacted]";
    }

    /**
     * Plain text, dynamic placeholder or bounded geometric element.
     *
     * @param id stable unique identifier
     * @param text editable literal or fallback text
     * @param language French or Arabic
     * @param x millimeters from physical left
     * @param y millimeters from top
     * @param width allocated millimeters
     * @param style allowlisted typography
     * @param type optional kind; missing means text
     * @param height optional millimeters; missing uses legacy text height
     * @param direction optional text direction
     * @param dateTemplate whether date text contains an authored placeholder rather than a legacy prefix
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Element(String id, String text, String language, BigDecimal x, BigDecimal y, BigDecimal width,
        PaperStyle style, String type, BigDecimal height, String direction, Boolean dateTemplate)
    {
        public Element(String id, String text, String language, BigDecimal x, BigDecimal y, BigDecimal width,
            PaperStyle style, String type, BigDecimal height, String direction)
        {
            this(id, text, language, x, y, width, style, type, height, direction, null);
        }

        public Element(String id, String text, String language, BigDecimal x, BigDecimal y, BigDecimal width,
            PaperStyle style)
        {
            this(id, text, language, x, y, width, style, null, null, null);
        }

        @Override
        public String toString()
        {
            return "Element[redacted]";
        }
    }

    /**
     * Editable date placeholder, independent of print options.
     *
     * @param y top millimeters
     * @param style typography
     * @param x optional left millimeters
     * @param width optional millimeters
     * @param height optional millimeters
     * @param direction optional direction
     * @param enabled optional visibility; missing preserves the active legacy date
     * @param text optional literal date prefix
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DateSlot(BigDecimal y, PaperStyle style, BigDecimal x, BigDecimal width, BigDecimal height,
        String direction, Boolean enabled, String text)
    {
        public DateSlot(BigDecimal y, PaperStyle style)
        {
            this(y, style, null, null, null, null);
        }

        public DateSlot(BigDecimal y, PaperStyle style, BigDecimal x, BigDecimal width, BigDecimal height,
            String direction)
        {
            this(y, style, x, width, height, direction, null, null);
        }
    }

    /**
     * Safe typography and optional opaque styling.
     *
     * @param font sans, serif or mono
     * @param size points
     * @param align physical alignment
     * @param spacing line height
     * @param bold optional weight
     * @param italic optional slant
     * @param color optional hex ink
     * @param backgroundColor optional hex fill
     * @param lineWidth optional millimeter stroke
     * @param latinFont optional allowlisted Latin font identifier
     * @param arabicFont optional allowlisted Arabic font identifier
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record PaperStyle(String font, BigDecimal size, String align, BigDecimal spacing, Boolean bold,
        Boolean italic, String color, String backgroundColor, BigDecimal lineWidth, String latinFont, String arabicFont)
    {
        public PaperStyle(String font, BigDecimal size, String align, BigDecimal spacing)
        {
            this(font, size, align, spacing, null, null, null, null, null);
        }

        public PaperStyle(String font, BigDecimal size, String align, BigDecimal spacing, Boolean bold,
            Boolean italic, String color, String backgroundColor, BigDecimal lineWidth)
        {
            this(font, size, align, spacing, bold, italic, color, backgroundColor, lineWidth, null, null);
        }
    }

    /** Single value-free failure for malformed layouts and print requests. */
    static final class InvalidInput extends RuntimeException
    {
    }
}
