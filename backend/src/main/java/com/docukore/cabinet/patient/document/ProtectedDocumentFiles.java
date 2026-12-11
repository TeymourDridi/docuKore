package com.docukore.cabinet.patient.document;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;

/** Small shared protected-spool primitive; no provider-specific publication or clinical policy. */
final class ProtectedDocumentFiles
{
    /** Bound cooperative cancellation latency without invoking application code for every small read. */
    private static final long CHECKPOINT_BYTES = 4L * 1024 * 1024;
    /** Slow readers also recheck cancellation even if they have transferred little data. */
    private static final long CHECKPOINT_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(1);

    private ProtectedDocumentFiles()
    {
    }

    static Path root(Path path)
    {
        if (path == null || !path.isAbsolute())
        {
            throw unavailable();
        }
        Path normalized = path.normalize();
        try
        {
            Path current = normalized.getRoot();
            for (Path segment : normalized)
            {
                current = current.resolve(segment);
                if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS))
                {
                    ensureDirectory(current);
                }
                if (unsafeLink(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS))
                {
                    throw unavailable();
                }
            }
            restrict(normalized, true);
            return normalized;
        } catch (IOException | SecurityException exception)
        {
            throw unavailable(exception);
        }
    }

    static void ensureDirectory(Path directory) throws IOException
    {
        try
        {
            Files.createDirectory(directory);
        } catch (FileAlreadyExistsException exists)
        {
            if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS) || unsafeLink(directory))
            {
                throw unavailable(exists);
            }
        }
        restrict(directory, true);
    }

    private static boolean unsafeLink(Path path) throws IOException
    {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS))
        {
            return false;
        }
        var attributes = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class,
            LinkOption.NOFOLLOW_LINKS);
        // Windows junctions/reparse points may be reported as other rather than symbolic links.
        return attributes.isSymbolicLink() || attributes.isOther();
    }

    static void checkPath(Path root, Path path) throws IOException
    {
        if (!path.normalize().startsWith(root) || !path.isAbsolute())
        {
            throw unavailable();
        }
        Path current = root.getRoot();
        for (Path segment : path)
        {
            current = current.resolve(segment);
            if (unsafeLink(current))
            {
                throw unavailable();
            }
        }
    }

    static StagedOriginal stage(DocumentWriterOwnership ownership, InputStream input,
        OriginalDocumentStorage.Candidate candidate, Long expectedLength, DocumentUploadValidator validator,
        DocumentTransferObserver observer)
    {
        if (input == null || observer == null)
        {
            throw unavailable();
        }
        var guard = ownership.acquire(candidate);
        boolean created = false;
        boolean transferred = false;
        try
        {
            guard.check();
            observer.before("STAGE", null);
            guard.check();
            ownership.createAttempt(candidate, guard);
            created = true;
            Path scratch = guard.directory();
            Path file = scratch.resolve("payload.stage");
            checkPath(scratch, file);
            Files.createFile(file);
            restrict(file, false);
            MessageDigest digest = sha256();
            long size = 0;
            try (var output = Files.newOutputStream(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))
            {
                byte[] buffer = new byte[64 * 1024];
                long lastBytes = 0;
                long lastCheck = System.nanoTime();
                int count;
                while ((count = readSource(input, buffer)) != -1)
                {
                    guard.check();
                    if (count > 0)
                    {
                        output.write(buffer, 0, count);
                        digest.update(buffer, 0, count);
                        size = Math.addExact(size, count);
                    }
                    if (size - lastBytes >= CHECKPOINT_BYTES || System.nanoTime() - lastCheck >= CHECKPOINT_NANOS)
                    {
                        observer.checkpoint();
                        lastBytes = size;
                        lastCheck = System.nanoTime();
                    }
                }
            }
            if (expectedLength != null && expectedLength != size)
            {
                throw new DocumentStorageException(DocumentStorageException.Code.LENGTH_MISMATCH);
            }
            guard.check();
            observer.checkpoint();
            String mediaType = validator.validate(file, scratch);
            guard.check();
            observer.checkpoint();
            var staged = new StagedOriginal(file, candidate, size, HexFormat.of().formatHex(digest.digest()),
                mediaType, ownership, guard);
            transferred = true;
            return staged;
        } catch (IOException exception)
        {
            throw unavailable(exception);
        } finally
        {
            if (!transferred)
            {
                try
                {
                    if (created)
                    {
                        ownership.cleanup(candidate, guard);
                    }
                } catch (RuntimeException ignored)
                {
                    // Leave the exact marked tree for recovery; never mask an admission/cancellation failure.
                } finally
                {
                    guard.close();
                }
            }
        }
    }

    private static int readSource(InputStream input, byte[] buffer) throws IOException
    {
        try
        {
            int count = input.read(buffer);
            if (count < -1 || count > buffer.length)
            {
                throw unavailable();
            }
            return count;
        } catch (RuntimeException failure)
        {
            // Protect untrusted transport details without translating durable callbacks outside this read.
            throw unavailable(failure);
        }
    }

    static MessageDigest sha256()
    {
        try
        {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception)
        {
            throw unavailable(exception);
        }
    }

    static void restrict(Path path, boolean directory) throws IOException
    {
        var posix = Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null)
        {
            posix.setPermissions(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
            return;
        }
        var acl = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl == null)
        {
            throw unavailable();
        }
        var entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(acl.getOwner())
            .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build();
        acl.setAcl(List.of(entry));
    }

    static DocumentStorageException unavailable()
    {
        return new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE);
    }

    static DocumentStorageException unavailable(Throwable original)
    {
        if (original instanceof DocumentStorageException safe
            && safe.code() == DocumentStorageException.Code.UNAVAILABLE)
        {
            return safe;
        }
        return new DocumentStorageException(DocumentStorageException.Code.UNAVAILABLE, original);
    }
}
