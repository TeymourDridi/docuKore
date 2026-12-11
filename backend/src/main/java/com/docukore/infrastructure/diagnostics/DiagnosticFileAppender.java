package com.docukore.infrastructure.diagnostics;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.FileAppender;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.EnumSet;
import java.util.List;

/** Establish the dedicated directory and file permissions before Logback opens its append stream. */
public final class DiagnosticFileAppender extends FileAppender<ILoggingEvent>
{
    @Override
    public void openFile(String name) throws IOException
    {
        Path file = Path.of(name).toAbsolutePath().normalize();
        Path directory = file.getParent();
        if (directory == null || directory.getParent() == null
            || !"diagnostics.log".equals(file.getFileName().toString()))
        {
            throw new IOException("A dedicated diagnostic directory is required");
        }
        Path current = directory.getRoot();
        for (Path segment : directory)
        {
            current = current.resolve(segment);
            if (Files.notExists(current, LinkOption.NOFOLLOW_LINKS))
            {
                try
                {
                    Files.createDirectory(current);
                } catch (FileAlreadyExistsException raced)
                {
                    // Validate the winning entry below before using it.
                }
            }
            requireType(current, true);
        }
        restrict(directory, true);
        try
        {
            Files.createFile(file);
        } catch (FileAlreadyExistsException existing)
        {
            // Preserve earlier runs. Never truncate the file or follow a replacement link.
        }
        requireType(file, false);
        restrict(file, false);
        super.openFile(file.toString());
    }

    private static void requireType(Path path, boolean directory) throws IOException
    {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink() || attributes.isOther()
            || !(directory ? attributes.isDirectory() : attributes.isRegularFile()))
        {
            throw new IOException("Unsafe diagnostic destination");
        }
    }

    private static void restrict(Path path, boolean directory) throws IOException
    {
        var owner = path.getFileSystem().getUserPrincipalLookupService()
            .lookupPrincipalByName(System.getProperty("user.name"));
        if (!owner.equals(Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)))
        {
            throw new IOException("Diagnostic destination is not owned by the current account");
        }
        var posix = Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null)
        {
            posix.setPermissions(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
            return;
        }
        var acl = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (acl == null)
        {
            throw new IOException("Owner-only diagnostic permissions are unavailable");
        }
        acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
            .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build()));
    }
}
