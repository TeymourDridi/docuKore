package com.docukore.infrastructure.diagnostics;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Cycle-safe, budget-bounded throwable graph projection using verified binary symbols and
 * allowlisted protocol metadata without rendering raw exception messages or source filenames.
 */
public final class SafeFailureProjection
{
    /** Preserve normal Java traces in full, but don't let a synthetic throwable graph exhaust a diagnostic sink. */
    private static final int MAX_FRAMES = 4096;
    /** Also bounds recursion, cyclic graphs and repeated references in suppressed arrays. */
    private static final int MAX_EDGES = 128;
    /** Never pass an arbitrary upstream string (in particular a path or a URL) to a class loader. */
    private static final Pattern BINARY_NAME = Pattern.compile("[a-zA-Z_$][\\w$]*(?:\\.[a-zA-Z_$][\\w$]*)*");
    private static final ClassValue<Set<String>> METHODS = new ClassValue<>()
    {
        @Override
        protected Set<String> computeValue(Class<?> type)
        {
            return Arrays.stream(type.getDeclaredMethods()).map(Method::getName)
                .collect(Collectors.toUnmodifiableSet());
        }
    };

    /** Identity, not throwable-defined equality; even SQL next/suppressed chains can be circular. */
    private final Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    /** Only verified code symbols, numbers and protocol-specific safe fields are appended. */
    private final StringBuilder output = new StringBuilder();
    private final Function<Throwable, String> extraFields;
    private final Function<Throwable, Throwable> extraOriginal;
    /** Remaining frame and edge budgets are shared across this whole graph. */
    private int frames = MAX_FRAMES;
    /** Each reference, including a duplicate reference, spends one edge. */
    private int edges = MAX_EDGES;

    private SafeFailureProjection(Function<Throwable, String> extraFields,
                                  Function<Throwable, Throwable> extraOriginal)
    {
        this.extraFields = extraFields;
        this.extraOriginal = extraOriginal;
    }

    /**
     * Project verified stack frames and bounded SQL metadata for protected diagnostic destinations.
     *
     * @param failure original or redacted throwable
     * @return value-free diagnostic graph projection
     */
    public static String render(Throwable failure)
    {
        return render(failure, ignored -> null, ignored -> null);
    }

    /**
     * Project verified stack frames, bounded SQL metadata and caller-supplied bounded protocol fields.
     *
     * @param failure original or redacted throwable
     * @param extraFields optional hook returning bounded value-free protocol fields for a node
     * @param extraOriginal optional hook returning a privately retained original throwable for a node
     * @return value-free diagnostic graph projection
     */
    public static String render(Throwable failure, Function<Throwable, String> extraFields,
                                Function<Throwable, Throwable> extraOriginal)
    {
        var projection = new SafeFailureProjection(extraFields, extraOriginal);
        projection.append("", failure);
        return projection.output.toString();
    }

    private void append(String relation, Throwable failure)
    {
        if (failure == null || edges == 0)
        {
            return;
        }
        if (!output.isEmpty())
        {
            output.append('\n');
        }
        output.append(relation);
        if (--edges == 0)
        {
            output.append("[additional failures omitted]");
            return;
        }
        if (!seen.add(failure))
        {
            output.append("[already shown]");
            return;
        }
        Class<?> type = failure.getClass();
        output.append(type == resolve(type.getName()) ? type.getName() : "Throwable");
        String protocolFields = extraFields.apply(failure);
        if (protocolFields != null && !protocolFields.isEmpty())
        {
            output.append(' ').append(protocolFields);
        }
        if (failure instanceof SQLException driver)
        {
            output.append(' ').append(RedactedPersistenceFailure.sqlEvidence(driver));
        }
        appendFrames(failure.getStackTrace());
        Throwable customOriginal = extraOriginal.apply(failure);
        if (customOriginal != null)
        {
            append("Original: ", customOriginal);
        } else if (failure instanceof RedactedPersistenceFailure persistence)
        {
            append("Original: ", persistence.retainedSqlFailure());
        }
        append("Caused by: ", failure.getCause());
        if (failure instanceof SQLException driver)
        {
            append("Next SQLException: ", driver.getNextException());
        }
        for (var suppressed : failure.getSuppressed())
        {
            if (edges == 0)
            {
                break;
            }
            append("Suppressed: ", suppressed);
        }
    }

    private void appendFrames(StackTraceElement[] stack)
    {
        for (var frame : stack)
        {
            if (frames == 0)
            {
                output.append("\n  [additional frames omitted]");
                break;
            }
            frames--;
            Class<?> type = resolve(frame.getClassName());
            if (type != null && hasMethod(type, frame.getMethodName()))
            {
                output.append("\n  at ").append(type.getName()).append('.').append(frame.getMethodName());
                if (frame.getLineNumber() > 0)
                {
                    output.append(':').append(frame.getLineNumber());
                }
            } else
            {
                output.append("\n  [unverified frame]");
            }
        }
    }

    private static Class<?> resolve(String name)
    {
        if (name.length() > 256 || !BINARY_NAME.matcher(name).matches())
        {
            return null;
        }
        try
        {
            return Class.forName(name, false, SafeFailureProjection.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError | SecurityException unavailable)
        {
            return null;
        }
    }

    private static boolean hasMethod(Class<?> type, String name)
    {
        if (name.equals("<init>") || name.equals("<clinit>"))
        {
            return true;
        }
        try
        {
            return METHODS.get(type).contains(name);
        } catch (LinkageError | SecurityException unavailable)
        {
            return false;
        }
    }
}
