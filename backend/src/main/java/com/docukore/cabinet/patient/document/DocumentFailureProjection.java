package com.docukore.cabinet.patient.document;

import software.amazon.awssdk.services.s3.model.S3Exception;

import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Document diagnostics may show original code locations and bounded protocol fields, never upstream free text. */
public final class DocumentFailureProjection
{
    /** Preserve normal Java traces in full, but don't let a synthetic throwable graph exhaust a diagnostic sink. */
    private static final int MAX_FRAMES = 4096;
    /** Also bounds recursion, cyclic graphs and repeated references in suppressed arrays. */
    private static final int MAX_EDGES = 128;
    /** Never pass an arbitrary upstream string (in particular a path or a URL) to a class loader. */
    private static final Pattern BINARY_NAME = Pattern.compile("[a-zA-Z_$][\\w$]*(?:\\.[a-zA-Z_$][\\w$]*)*");
    /** Method names are emitted only when verified against a local class, not just because they look like Java. */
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
    /** Remaining frame and edge budgets are shared across this whole graph. */
    private int frames = MAX_FRAMES;
    /** Each reference, including a duplicate reference, spends one edge. */
    private int edges = MAX_EDGES;

    private DocumentFailureProjection()
    {
    }

    /**
     * Projects original frames and safe protocol metadata; never renders the raw throwable tree or source filenames.
     * @param failure original or safely translated document failure
     * @return evidence for an authorized diagnostic output, never a replacement throwable
     */
    public static String render(Throwable failure)
    {
        var projection = new DocumentFailureProjection();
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
        if (failure instanceof S3Exception service)
        {
            output.append(' ').append(S3DocumentDiagnostics.serviceFields(service));
        }
        if (failure instanceof SQLException driver)
        {
            output.append(' ').append(PatientDocumentPersistenceFailure.sqlEvidence(driver));
        }
        appendFrames(failure.getStackTrace());
        if (failure instanceof DocumentStorageException storage)
        {
            append("Original: ", storage.originalFailure());
        } else if (failure instanceof PatientDocumentPersistenceFailure persistence)
        {
            append("Original: ", persistence.originalFailure());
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
            return Class.forName(name, false, DocumentFailureProjection.class.getClassLoader());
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
