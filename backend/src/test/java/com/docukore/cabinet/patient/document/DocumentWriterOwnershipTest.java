package com.docukore.cabinet.patient.document;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies scratch ownership is backed by a live operating-system lock. */
class DocumentWriterOwnershipTest
{
    /** Isolated fictional scratch root. */
    @TempDir
    Path temporary;

    @Test
    void guardPrecedesArtifactsAndSurvivesRemovalOfTheEntireAttempt() throws Exception
    {
        var ownership = new DocumentWriterOwnership(temporary);
        var candidate = candidate(ownership);
        var restart = new DocumentWriterOwnership(temporary);
        Path lock;
        try (var guard = ownership.acquire(candidate))
        {
            Path expected = temporary.resolve(candidate.ownerId().toString()).resolve(candidate.instanceId().toString())
                .resolve(candidate.attemptId().toString());
            assertEquals(expected, guard.directory());
            assertFalse(Files.exists(expected.getParent().getParent()));
            ownership.createAttempt(candidate, guard);
            Files.writeString(expected.resolve("payload.stage"), "fictional");
            var busy = assertThrows(DocumentStorageException.class, () -> restart.acquire(candidate));
            assertEquals(DocumentStorageException.Code.WRITER_BUSY, busy.code());
            ownership.cleanup(candidate, guard);
            assertFalse(Files.exists(expected.getParent().getParent()));
            try (var identities = Files.list(temporary.resolve("writer-locks")))
            {
                lock = identities.findFirst().orElseThrow();
            }
            // A failed same-JVM contender must not close another descriptor and drop the process's POSIX lock.
            assertFalse(canLockInAnotherProcess(lock));
            guard.check();
        }
        assertTrue(canLockInAnotherProcess(lock));
        try (var guard = restart.acquire(candidate))
        {
            restart.verifyAttempt(candidate, guard);
            assertFalse(Files.exists(guard.directory()));
        }
    }

    @Test
    void differentAttemptsSharingAProtocolSlotReuseTheSameStableIdentity() throws Exception
    {
        var ownership = new DocumentWriterOwnership(temporary);
        var first = candidate(ownership).withOwnership(new UUID(0, 8), ownership.ownerId(), ownership.instanceId());
        var next = candidate(ownership).withOwnership(new UUID(0, 264), ownership.ownerId(), ownership.instanceId());
        try (var guard = ownership.acquire(first))
        {
            var busy = assertThrows(DocumentStorageException.class, () -> ownership.acquire(next));
            assertEquals(DocumentStorageException.Code.WRITER_BUSY, busy.code());
            assertFalse(Files.exists(guard.directory()));
        }
        try (var guard = ownership.acquire(next); var identities = Files.list(temporary.resolve("writer-locks")))
        {
            assertFalse(Files.exists(guard.directory()));
            assertEquals(1, identities.count());
        }
    }

    @Test
    void independentlyHeldOsLockPreventsAcquisition() throws Exception
    {
        var ownership = new DocumentWriterOwnership(temporary);
        var candidate = candidate(ownership);
        try (var guard = ownership.acquire(candidate))
        {
            assertFalse(Files.exists(guard.directory()));
        }
        Path lock;
        try (var identities = Files.list(temporary.resolve("writer-locks")))
        {
            lock = identities.findFirst().orElseThrow();
        }
        try (var channel = FileChannel.open(lock, StandardOpenOption.WRITE); var ignored = channel.lock())
        {
            var busy = assertThrows(DocumentStorageException.class, () -> ownership.acquire(candidate));
            assertEquals(DocumentStorageException.Code.WRITER_BUSY, busy.code());
        }
    }

    @Test
    void neverAdoptsExistingTreesAndRejectsMissingOrMismatchedMarkers() throws Exception
    {
        var ownership = new DocumentWriterOwnership(temporary);
        var candidate = candidate(ownership);
        try (var guard = ownership.acquire(candidate))
        {
            Path tree = Files.createDirectories(guard.directory());
            Path foreign = Files.writeString(tree.resolve("payload.stage"), "not-owned");
            Path marker = tree.resolve("owner.marker");
            assertThrows(DocumentStorageException.class, () -> ownership.createAttempt(candidate, guard));
            assertThrows(DocumentStorageException.class, () -> ownership.cleanup(candidate, guard));
            assertFalse(Files.exists(marker));
            Files.writeString(marker, "another-attempt");
            assertThrows(DocumentStorageException.class, () -> ownership.verifyAttempt(candidate, guard));
            assertThrows(DocumentStorageException.class, () -> ownership.cleanup(candidate, guard));
            assertEquals("not-owned", Files.readString(foreign));
            assertEquals("another-attempt", Files.readString(marker));
        }
    }

    @Test
    void markerBindsProviderAndKeyInAdditionToTheScratchPath() throws Exception
    {
        var ownership = new DocumentWriterOwnership(temporary);
        var candidate = candidate(ownership);
        Path payload;
        try (var guard = ownership.acquire(candidate))
        {
            ownership.createAttempt(candidate, guard);
            payload = Files.writeString(guard.directory().resolve("payload.stage"), "fictional");
        }
        var alternatives = java.util.List.of(
            new OriginalDocumentStorage.Candidate(OriginalDocumentStorage.Provider.S3, candidate.key()),
            new OriginalDocumentStorage.Candidate(candidate.provider(), UUID.randomUUID() + "/" + UUID.randomUUID()));
        for (var foreign : alternatives)
        {
            var mismatch = foreign.withOwnership(candidate.attemptId(), candidate.ownerId(), candidate.instanceId());
            try (var guard = ownership.acquire(mismatch))
            {
                assertThrows(DocumentStorageException.class, () -> ownership.cleanup(mismatch, guard));
                assertEquals("fictional", Files.readString(payload));
            }
        }
    }

    @Test
    void cancelledClosedAndForeignGuardsCannotCleanScratch() throws Exception
    {
        var ownership = new DocumentWriterOwnership(temporary);
        var candidate = candidate(ownership);
        var guard = ownership.acquire(candidate);
        try (guard)
        {
            ownership.createAttempt(candidate, guard);
            Path payload = Files.writeString(guard.directory().resolve("payload.stage"), "fictional");
            var foreign = candidate.withOwnership(UUID.randomUUID(), ownership.ownerId(), ownership.instanceId());
            assertThrows(DocumentStorageException.class, () -> ownership.cleanup(foreign, guard));
            assertTrue(Files.exists(payload));
            guard.cancel();
            assertThrows(DocumentStorageException.class, guard::check);
            assertThrows(DocumentStorageException.class, () -> ownership.cleanup(candidate, guard));
        }
        assertThrows(DocumentStorageException.class, () -> ownership.cleanup(candidate, guard));
    }

    private static boolean canLockInAnotherProcess(Path lock) throws Exception
    {
        String classes = Path.of(LockProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI())
            .toString();
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp", classes, LockProbe.class.getName(), lock.toString()).start();
        try
        {
            assertTrue(child.waitFor(20, TimeUnit.SECONDS));
            int result = child.exitValue();
            assertTrue(result == 0 || result == 11, "Independent lock probe failed to run");
            return result == 0;
        } finally
        {
            if (child.isAlive())
            {
                child.destroyForcibly().waitFor();
            }
        }
    }

    /** No application classes or test framework needed in the independent JVM. */
    public static final class LockProbe
    {
        public static void main(String[] args) throws Exception
        {
            boolean acquired;
            try (var channel = FileChannel.open(Path.of(args[0]), StandardOpenOption.WRITE);
                 var lock = channel.tryLock())
            {
                acquired = lock != null;
            }
            System.exit(acquired ? 0 : 11);
        }
    }

    private static OriginalDocumentStorage.Candidate candidate(DocumentWriterOwnership ownership)
    {
        return new OriginalDocumentStorage.Candidate(OriginalDocumentStorage.Provider.FILESYSTEM,
            UUID.randomUUID() + "/" + UUID.randomUUID()).withOwnership(UUID.randomUUID(), ownership.ownerId(),
                ownership.instanceId());
    }
}
