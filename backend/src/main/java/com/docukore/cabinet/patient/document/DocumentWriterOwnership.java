package com.docukore.cabinet.patient.document;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** Stable installation lock stripes exclude physical writers independently of the removable scratch namespace. */
public final class DocumentWriterOwnership
{
    /** Frozen on-disk protocol: never resize, rename or unlink these identities during ordinary operation. */
    private static final int LOCK_STRIPES = 256;
    /** JVM arbitration precedes descriptor open: on POSIX closing a contender's descriptor can drop our OS lock. */
    private static final Set<Path> HELD_LOCKS = ConcurrentHashMap.newKeySet();
    /** Process identity shared by storage adapters in this JVM. */
    private static final UUID PROCESS_INSTANCE = UUID.randomUUID();
    /** Protected installation scratch directory. */
    private final Path root;
    /** Stable canonical directory, outside every removable owner/instance/attempt tree. */
    private final Path locks;
    /** Installation identity. */
    private final UUID ownerId;
    /** Current process identity. */
    private final UUID instanceId;

    public DocumentWriterOwnership(Path scratchRoot)
    {
        this(scratchRoot, volumeIdentity(scratchRoot), PROCESS_INSTANCE);
    }

    public DocumentWriterOwnership(Path scratchRoot, UUID ownerId, UUID instanceId)
    {
        this.root = ProtectedDocumentFiles.root(scratchRoot);
        this.ownerId = java.util.Objects.requireNonNull(ownerId);
        this.instanceId = java.util.Objects.requireNonNull(instanceId);
        try
        {
            this.locks = ProtectedDocumentFiles.root(root.resolve("writer-locks")).toRealPath();
        } catch (IOException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        }
    }

    private static synchronized UUID volumeIdentity(Path scratchRoot)
    {
        Path directory = ProtectedDocumentFiles.root(scratchRoot);
        Path lockPath = directory.resolve("volume.lock");
        Path marker = directory.resolve("volume.marker");
        try
        {
            ProtectedDocumentFiles.checkPath(directory, lockPath);
            ProtectedDocumentFiles.checkPath(directory, marker);
            try (var channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS))
            {
                ProtectedDocumentFiles.restrict(lockPath, false);
                try (var ignored = channel.lock())
                {
                    return readOrCreateVolumeMarker(marker);
                }
            }
        } catch (IOException | RuntimeException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        }
    }

    private static UUID readOrCreateVolumeMarker(Path marker) throws IOException
    {
        if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS))
        {
            Files.writeString(marker, UUID.randomUUID().toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            ProtectedDocumentFiles.restrict(marker, false);
            try (var identity = FileChannel.open(marker, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))
            {
                identity.force(true);
            }
        }
        return UUID.fromString(Files.readString(marker, StandardCharsets.UTF_8));
    }

    public UUID ownerId()
    {
        return ownerId;
    }

    public UUID instanceId()
    {
        return instanceId;
    }

    /**
     * Acquires only the stable guard. Admission or cleanup verification must precede any attempt artifacts.
     * @param candidate upload attempt owned by this installation
     * @return the exclusive guard, which the caller must close
     */
    public Guard acquire(OriginalDocumentStorage.Candidate candidate)
    {
        if (candidate == null || candidate.attemptId() == null || !ownerId.equals(candidate.ownerId())
            || candidate.instanceId() == null || candidate.provider() == null || candidate.key() == null)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        int stripe = Math.floorMod(candidate.attemptId().hashCode(), LOCK_STRIPES);
        Path identity = locks.resolve("slot-" + stripe + ".lock");
        if (!HELD_LOCKS.add(identity))
        {
            throw busy();
        }
        FileChannel channel = null;
        FileLock lock = null;
        boolean acquired = false;
        try
        {
            ProtectedDocumentFiles.checkPath(locks, identity);
            channel = FileChannel.open(identity, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
            // Metadata changes can open and close a descriptor. Do not touch this inode again once locked.
            ProtectedDocumentFiles.restrict(identity, false);
            try
            {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException exception)
            {
                throw new DocumentStorageException(DocumentStorageException.Code.WRITER_BUSY, exception);
            }
            if (lock == null)
            {
                throw busy();
            }
            Path directory = root.resolve(ownerId.toString()).resolve(candidate.instanceId().toString())
                .resolve(candidate.attemptId().toString());
            var guard = new Guard(candidate, directory, identity, channel, lock);
            acquired = true;
            return guard;
        } catch (IOException | SecurityException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        } finally
        {
            if (!acquired)
            {
                release(channel, lock, identity);
            }
        }
    }

    /**
     * Only an exclusively created directory can receive a marker; never adopt an existing partial tree.
     * @param candidate upload attempt to identify in the new ownership marker
     * @param guard exclusive guard held for that candidate
     */
    void createAttempt(OriginalDocumentStorage.Candidate candidate, Guard guard)
    {
        Path directory = checkedDirectory(candidate, guard);
        try
        {
            ProtectedDocumentFiles.checkPath(root, directory);
            ProtectedDocumentFiles.ensureDirectory(directory.getParent().getParent());
            ProtectedDocumentFiles.ensureDirectory(directory.getParent());
            Files.createDirectory(directory);
            ProtectedDocumentFiles.restrict(directory, true);
            Path marker = directory.resolve("owner.marker");
            Files.writeString(marker, marker(candidate), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            ProtectedDocumentFiles.restrict(marker, false);
            try (var channel = FileChannel.open(marker, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))
            {
                channel.force(true);
            }
        } catch (IOException | SecurityException exception)
        {
            // A crash or failure during creation can leave a partial tree. It must not silently become ours.
            throw ProtectedDocumentFiles.unavailable(exception);
        }
    }

    /**
     * Validates any existing attempt before provider mutation. Absence alone is never a writer/settlement proof.
     * @param candidate upload attempt whose ownership marker must match if present
     * @param guard exclusive guard held for that candidate
     */
    public void verifyAttempt(OriginalDocumentStorage.Candidate candidate, Guard guard)
    {
        Path directory = checkedDirectory(candidate, guard);
        try
        {
            hasOwnedTree(candidate, directory);
        } catch (IOException | SecurityException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        }
    }

    public void cleanup(OriginalDocumentStorage.Candidate candidate, Guard guard)
    {
        Path directory = checkedDirectory(candidate, guard);
        try
        {
            if (hasOwnedTree(candidate, directory))
            {
                Path marker = directory.resolve("owner.marker");
                // Keep the ownership proof until all descendants have been removed, including crashed parser scratch.
                List<Path> contents;
                try (var paths = Files.walk(directory))
                {
                    contents = paths.sorted(Comparator.reverseOrder()).toList();
                }
                for (Path path : contents)
                {
                    if (!path.equals(directory) && !path.equals(marker))
                    {
                        guard.check();
                        ProtectedDocumentFiles.checkPath(root, path);
                        Files.delete(path);
                    }
                }
                guard.check();
                Files.delete(marker);
                Files.delete(directory);
            }
            // Only remove empty exact parents. Siblings can be owned by other live attempts/processes.
            Path instance = directory.getParent();
            removeIfEmpty(instance);
            removeIfEmpty(instance.getParent());
        } catch (IOException | java.io.UncheckedIOException | SecurityException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        }
    }

    private Path checkedDirectory(OriginalDocumentStorage.Candidate candidate, Guard guard)
    {
        if (guard == null || guard.owner() != this || !guard.candidate.equals(candidate))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        return guard.directory();
    }

    private boolean hasOwnedTree(OriginalDocumentStorage.Candidate candidate, Path directory) throws IOException
    {
        ProtectedDocumentFiles.checkPath(root, directory);
        BasicFileAttributes attributes;
        try
        {
            attributes = Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent)
        {
            return false;
        }
        Path marker = directory.resolve("owner.marker");
        if (attributes.isDirectory() && Files.notExists(marker, LinkOption.NOFOLLOW_LINKS))
        {
            // A crash can split mkdir/marker creation or marker removal/rmdir. Under the guard, rmdir
            // atomically removes only an empty directory; an unmarked tree with any content still fails closed.
            Files.delete(directory);
            return false;
        }
        if (!attributes.isDirectory() || !Files.notExists(directory.resolve("writer.lock"), LinkOption.NOFOLLOW_LINKS)
            || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        ProtectedDocumentFiles.checkPath(root, marker);
        byte[] expected = marker(candidate).getBytes(StandardCharsets.UTF_8);
        try (var input = Files.newInputStream(marker, LinkOption.NOFOLLOW_LINKS))
        {
            if (!Arrays.equals(expected, input.readNBytes(expected.length + 1)))
            {
                throw ProtectedDocumentFiles.unavailable();
            }
        }
        return true;
    }

    private void removeIfEmpty(Path directory) throws IOException
    {
        ProtectedDocumentFiles.checkPath(root, directory);
        try
        {
            if (!Files.readAttributes(directory, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).isDirectory())
            {
                throw ProtectedDocumentFiles.unavailable();
            }
            Files.delete(directory);
        } catch (DirectoryNotEmptyException | NoSuchFileException ignored)
        {
            // Sibling attempts and concurrent pruning of their common parents are normal.
        }
    }

    private static String marker(OriginalDocumentStorage.Candidate candidate)
    {
        String keyHash = java.util.HexFormat.of().formatHex(ProtectedDocumentFiles.sha256()
            .digest(candidate.key().getBytes(StandardCharsets.UTF_8)));
        return "guard-v2\n" + candidate.provider() + "\n" + keyHash + "\n" + candidate.ownerId() + "\n"
            + candidate.instanceId() + "\n" + candidate.attemptId();
    }

    private static DocumentStorageException busy()
    {
        return new DocumentStorageException(DocumentStorageException.Code.WRITER_BUSY);
    }

    private static void release(FileChannel channel, FileLock lock, Path identity)
    {
        try
        {
            if (lock != null && lock.isValid())
            {
                lock.release();
            }
        } catch (IOException ignored)
        {
            // Closing the channel is the final lock release boundary.
        } finally
        {
            try
            {
                if (channel != null)
                {
                    channel.close();
                }
            } catch (IOException ignored)
            {
                // A still-open descriptor must continue to exclude future contenders in this JVM.
            } finally
            {
                if (channel == null || !channel.isOpen())
                {
                    HELD_LOCKS.remove(identity);
                }
            }
        }
    }

    /** Live ownership proof; cancellation fences writes while retaining the OS lock until close. */
    public final class Guard implements AutoCloseable
    {
        /** Exact attempt identity. */
        private final OriginalDocumentStorage.Candidate candidate;
        /** Removable exact attempt path; it need not exist. */
        private final Path directory;
        /** Stable canonical installation lock path. */
        private final Path identity;
        /** Channel whose lifetime owns the lock. */
        private final FileChannel channel;
        /** Cross-process exclusive lease. */
        private final FileLock lock;
        /** Explicit cancellation fence. */
        private volatile boolean cancelled;
        /** Idempotent release state. */
        private volatile boolean closed;

        private Guard(OriginalDocumentStorage.Candidate candidate, Path directory, Path identity, FileChannel channel,
            FileLock lock)
        {
            this.candidate = candidate;
            this.directory = directory;
            this.identity = identity;
            this.channel = channel;
            this.lock = lock;
        }

        private DocumentWriterOwnership owner()
        {
            return DocumentWriterOwnership.this;
        }

        public Path directory()
        {
            check();
            return directory;
        }

        public void check()
        {
            if (closed || cancelled || !channel.isOpen() || !lock.isValid() || Thread.currentThread().isInterrupted())
            {
                throw ProtectedDocumentFiles.unavailable();
            }
        }

        public void cancel()
        {
            cancelled = true;
        }

        @Override
        public synchronized void close()
        {
            if (!closed)
            {
                closed = true;
                release(channel, lock, identity);
            }
        }
    }
}
