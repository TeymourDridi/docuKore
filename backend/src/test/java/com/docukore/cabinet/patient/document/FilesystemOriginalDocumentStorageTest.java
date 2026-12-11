package com.docukore.cabinet.patient.document;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** Proves immutable, restart-safe, exact-byte storage and sanitized failure handling. */
class FilesystemOriginalDocumentStorageTest
{
    /** Isolated fictional storage root. */
    @TempDir
    Path temporary;

    @Test
    void rejectedAdmissionLeavesNoAttemptAndPreservesFenceFailure() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        byte[] bytes = DocumentTestFiles.png();
        Path ownerDirectory = temporary.resolve("scratch").resolve(candidate.ownerId().toString());
        var denied = new IllegalStateException("Fictional cancellation");
        var observer = new DocumentTransferObserver()
        {
            @Override
            public void before(String phase, String handle)
            {
                assertEquals("STAGE", phase);
                assertEquals(null, handle);
                assertFalse(Files.exists(ownerDirectory));
                assertBusy(() -> storage.cleanScratch(candidate, () -> fail("busy fence must not run")));
                throw denied;
            }
        };
        assertSame(denied, assertThrows(IllegalStateException.class,
            () -> storage.stage(new ByteArrayInputStream(bytes), candidate, null, observer)));
        assertFalse(Files.exists(ownerDirectory));
        try (var staged = storage.stage(new ByteArrayInputStream(bytes), candidate, null))
        {
            assertEquals(bytes.length, staged.size());
        }
        assertFalse(Files.exists(ownerDirectory));
    }

    @Test
    void checkpointDenialWhileSpoolingPreservesTheFailureAndDeletesOwnedPayload() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        Path owner = temporary.resolve("scratch").resolve(candidate.ownerId().toString());
        var denied = new IllegalStateException("Fictional durable cancellation");
        var checks = new AtomicInteger();
        var observer = new DocumentTransferObserver()
        {
            @Override
            public void checkpoint()
            {
                checks.incrementAndGet();
                assertTrue(Files.exists(owner));
                throw denied;
            }
        };
        assertSame(denied, assertThrows(IllegalStateException.class, () -> storage.stage(
            new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null, observer)));
        assertEquals(1, checks.get());
        assertFalse(Files.exists(owner));
    }

    @Test
    void publishesExactBytesAndReopensRangeAfterRestart() throws Exception
    {
        var storage = storage();
        UUID cabinet = UUID.randomUUID();
        UUID document = UUID.randomUUID();
        var candidate = storage.prepare(cabinet, document);
        byte[] bytes = DocumentTestFiles.png();
        OriginalDocumentStorage.Receipt receipt;
        try (var staged = storage.stage(new ByteArrayInputStream(bytes), candidate, (long) bytes.length))
        {
            assertEquals("image/png", staged.mediaType());
            assertEquals(bytes.length, staged.size());
            assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)), staged.sha256());
            receipt = storage.publish(candidate, staged);
        }
        assertEquals(candidate.receipt(), storage().prepare(cabinet, document).receipt());
        try (InputStream stream = storage().open(receipt, 0, bytes.length))
        {
            assertArrayEquals(bytes, stream.readAllBytes());
        }
        try (InputStream stream = storage().open(receipt, 3, 7))
        {
            assertArrayEquals(java.util.Arrays.copyOfRange(bytes, 3, 10), stream.readAllBytes());
        }
        assertThrows(DocumentStorageException.class, () -> storage().delete(receipt));
        assertThrows(DocumentStorageException.class, () -> storage().abort(candidate));
        assertThrows(DocumentStorageException.class,
            () -> storage().abort(candidate, () -> fail("Legacy cleanup cannot verify or erase bytes")));
        try (var original = storage().open(receipt, 0, bytes.length))
        {
            assertArrayEquals(bytes, original.readAllBytes());
        }
        storage().cleanAttempt(candidate, () -> null, () -> fail("no provider call to acknowledge"));
        storage().cleanAttempt(candidate, () -> null, () -> fail("no provider call to acknowledge"));
        assertThrows(DocumentStorageException.class, () -> storage().open(receipt, 0, 1));
    }

    @Test
    void restartAbortRemovesUnpublishedScratchAndDoesNotCrossCabinet() throws Exception
    {
        var storage = storage();
        var first = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var second = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        byte[] bytes = DocumentTestFiles.png();
        OriginalDocumentStorage.Receipt receipt;
        try (var other = storage.stage(new ByteArrayInputStream(bytes), second, null))
        {
            receipt = storage.publish(second, other);
        }
        try (var stage = storage.stage(new ByteArrayInputStream(bytes), first, null))
        {
            assertBusy(() -> storage().cleanAttempt(first, () -> fail("busy fence must not run"),
                () -> fail("no provider call to acknowledge")));
            assertTrue(Files.exists(stage.path()), "Cleanup must not remove active owned scratch");
            try (InputStream stream = storage().open(receipt, 0, bytes.length))
            {
                assertArrayEquals(bytes, stream.readAllBytes());
            }
        }
    }

    @Test
    void restartFinishesErasureWhenOnlyTheEmptyAttemptDirectorySurvived() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var ownership = new DocumentWriterOwnership(temporary.resolve("scratch"));
        Path tree;
        try (var guard = ownership.acquire(candidate))
        {
            ownership.createAttempt(candidate, guard);
            tree = guard.directory();
            // Simulate loss between the last two unlinks: the marker is gone, but rmdir never ran.
            Files.delete(tree.resolve("owner.marker"));
        }
        storage().cleanAttempt(candidate, () -> null, () -> fail("no outstanding provider call"));
        assertFalse(Files.exists(tree));
    }

    @Test
    void restartCleansRealStagingAndPdfBoxScratchAfterAbruptWriterExit() throws Exception
    {
        var candidate = storage().prepare(UUID.randomUUID(), UUID.randomUUID());
        Path tree = temporary.resolve("scratch").resolve(candidate.ownerId().toString())
            .resolve(candidate.instanceId().toString()).resolve(candidate.attemptId().toString());
        // Use an argument file: the installed test classpath can exceed the Windows command-line limit.
        String classpath = System.getProperty("java.class.path").replace('\\', '/');
        Path arguments = Files.writeString(temporary.resolve("writer.args"), "-cp\n\"" + classpath + "\"\n"
            + CrashingWriter.class.getName() + "\n\"" + temporary.toString().replace('\\', '/') + "\"\n"
            + candidate.key() + "\n" + candidate.attemptId() + "\n" + candidate.instanceId());
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
            "@" + arguments).redirectErrorStream(true).start();
        try
        {
            assertTrue(child.waitFor(30, java.util.concurrent.TimeUnit.SECONDS), "Fixture writer did not exit");
            assertEquals(23, child.exitValue(), () -> "Fixture writer did not reach the crash point");
        } finally
        {
            if (child.isAlive())
            {
                child.destroyForcibly().waitFor();
            }
        }
        assertTrue(Files.size(tree.resolve("payload.stage")) > 0);
        try (var files = Files.list(tree))
        {
            assertTrue(files.anyMatch(path -> !java.util.Set.of("owner.marker", "payload.stage")
                .contains(path.getFileName().toString()) && path.toFile().length() > 0), "Missing PDFBox scratch");
        }
        storage().cleanAttempt(candidate, () -> null, () -> fail("no outstanding provider call"));
        assertFalse(Files.exists(tree));
    }

    /** Test-only writer exits without running try-with-resources or shutdown hooks. */
    public static final class CrashingWriter
    {
        public static void main(String[] args) throws Exception
        {
            Path root = Path.of(args[0]);
            Path scratch = root.resolve("scratch");
            var ownership = new DocumentWriterOwnership(scratch);
            var candidate = new OriginalDocumentStorage.Candidate(OriginalDocumentStorage.Provider.FILESYSTEM, args[1])
                .withOwnership(UUID.fromString(args[2]), ownership.ownerId(), UUID.fromString(args[3]));
            var storage = new FilesystemOriginalDocumentStorage(root.resolve("originals"), scratch,
                new DocumentUploadValidator(), ownership);
            try (var staged = storage.stage(new ByteArrayInputStream(DocumentTestFiles.pdf(false)), candidate, null);
                 var cache = new org.apache.pdfbox.io.ScratchFile(staged.path().getParent().toFile());
                 var buffer = cache.createBuffer())
            {
                buffer.write(new byte[16384]);
                Runtime.getRuntime().halt(23);
            }
        }
    }

    @Test
    void rejectsAnotherAttemptForTheSameKeyAndRetainsTheGuardAfterPublication() throws Exception
    {
        var storage = storage();
        UUID cabinet = UUID.randomUUID();
        UUID reserved = UUID.randomUUID();
        var candidate = storage.prepare(cabinet, reserved);
        assertEquals(reserved, candidate.attemptId());
        assertEquals(cabinet + "/" + reserved, candidate.key());
        var other = candidate.withOwnership(UUID.randomUUID(), candidate.ownerId(), candidate.instanceId());
        byte[] bytes = DocumentTestFiles.png();
        assertThrows(DocumentStorageException.class, () -> storage.stage(new ByteArrayInputStream(bytes), other, null));
        try (var staged = storage.stage(new ByteArrayInputStream(bytes), candidate, null))
        {
            assertThrows(DocumentStorageException.class, () -> storage.publish(other, staged));
            assertFalse(Files.exists(temporary.resolve("originals").resolve(candidate.key())));
            storage.publish(candidate, staged);
            assertBusy(() -> storage().cleanAttempt(candidate, () -> fail("cannot fence an active writer"),
                () -> fail("no provider call to acknowledge")));
            assertTrue(Files.exists(staged.path()));
        }
        assertThrows(DocumentStorageException.class, () -> storage.eraseAfterSettlement(other, () -> null,
            call -> fail("Recorded settlement under the wrong guard")));
        assertArrayEquals(bytes, Files.readAllBytes(temporary.resolve("originals").resolve(candidate.key())));
    }

    @Test
    void publicationCallbackCannotReleaseItsOwnPhysicalGuard() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var publishing = new java.util.concurrent.atomic.AtomicReference<StagedOriginal>();
        var observer = new DocumentTransferObserver()
        {
            @Override
            public void checkpoint()
            {
                var active = publishing.get();
                if (active != null)
                {
                    assertThrows(DocumentStorageException.class, active::close);
                    assertBusy(() -> storage.cleanScratch(candidate, () -> fail("publication still owns the guard")));
                }
            }
        };
        byte[] bytes = DocumentTestFiles.png();
        try (var staged = storage.stage(new ByteArrayInputStream(bytes), candidate, null, observer))
        {
            publishing.set(staged);
            storage.publish(candidate, staged);
        }
        try (var original = storage.open(candidate.receipt(), 0, bytes.length))
        {
            assertArrayEquals(bytes, original.readAllBytes());
        }
    }

    @Test
    void fencedScratchCleanupNeverDeletesOriginalAndFenceDenialsPreserveEvidence() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        Path original = temporary.resolve("originals").resolve(candidate.key());
        Path payload;
        try (var staged = storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null))
        {
            storage.publish(candidate, staged);
            payload = staged.path();
            staged.retainScratch();
        }
        var denied = new IllegalStateException("Fictional stale fence");
        assertSame(denied, assertThrows(IllegalStateException.class, () -> storage.cleanScratch(candidate, () ->
        {
            throw denied;
        })));
        assertSame(denied, assertThrows(IllegalStateException.class, () -> storage.cleanAttempt(candidate, () ->
        {
            throw denied;
        }, () -> fail("no provider call to acknowledge"))));
        assertBusy(() -> storage.cleanAttempt(candidate, () -> new OriginalDocumentStorage.ProviderCall(
            "TRANSFERRING", "fictional", 1), () -> fail("unexpected provider acknowledgement")));
        assertTrue(Files.exists(payload));
        assertTrue(Files.exists(original));
        AtomicInteger fences = new AtomicInteger();
        storage.cleanScratch(candidate, fences::incrementAndGet);
        assertFalse(Files.exists(payload.getParent()));
        assertTrue(Files.exists(original));
        storage.cleanScratch(candidate, fences::incrementAndGet);
        assertEquals(2, fences.get());
        storage.cleanAttempt(candidate, () ->
        {
            fences.incrementAndGet();
            return null;
        }, () -> fail("no provider call to acknowledge"));
        assertFalse(Files.exists(original));
        assertEquals(3, fences.get());
    }

    @Test
    void preservesLegacyMarkerAndLockBeforeConsideringErasure() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        Path original = temporary.resolve("originals").resolve(candidate.key());
        Files.createDirectories(original.getParent());
        Files.writeString(original, "fictional original");
        Path tree = Files.createDirectories(temporary.resolve("scratch").resolve(candidate.ownerId().toString())
            .resolve(candidate.instanceId().toString()).resolve(candidate.attemptId().toString()));
        String keyHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
            candidate.key().getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String oldMarker = "FILESYSTEM\n" + keyHash + "\n" + candidate.ownerId() + "\n"
            + candidate.instanceId() + "\n" + candidate.attemptId();
        Path marker = Files.writeString(tree.resolve("owner.marker"), oldMarker);
        Path oldLock = Files.createFile(tree.resolve("writer.lock"));
        Path payload = Files.writeString(tree.resolve("payload.stage"), "legacy scratch");
        assertThrows(DocumentStorageException.class, () -> storage.cleanAttempt(candidate, () -> null,
            () -> fail("no provider call to acknowledge")));
        AtomicInteger checks = new AtomicInteger();
        assertThrows(DocumentStorageException.class, () -> storage.cleanScratch(candidate, checks::incrementAndGet));
        assertEquals(1, checks.get());
        assertThrows(DocumentStorageException.class,
            () -> storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null));
        assertEquals("fictional original", Files.readString(original));
        assertEquals(oldMarker, Files.readString(marker));
        assertTrue(Files.exists(oldLock));
        assertEquals("legacy scratch", Files.readString(payload));
    }

    @Test
    void failedCompletionIsNeverDispatchedOrDiscardedTwice() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var completions = new AtomicInteger();
        var denied = new IllegalStateException("Fictional uncertain completion");
        Path tree;
        var ownership = new DocumentWriterOwnership(temporary.resolve("scratch"));
        try (var staged = ProtectedDocumentFiles.stage(ownership, new ByteArrayInputStream(DocumentTestFiles.png()),
            candidate, null, new DocumentUploadValidator(), DocumentTransferObserver.NONE))
        {
            tree = staged.path().getParent();
            staged.publication(() ->
            {
                completions.incrementAndGet();
                throw denied;
            }, () -> fail("An uncertain completion must not be aborted by close"));
            assertSame(denied, assertThrows(IllegalStateException.class, staged::complete));
            assertThrows(DocumentStorageException.class, staged::complete);
        }
        assertEquals(1, completions.get());
        assertTrue(Files.exists(tree.resolve("payload.stage")));
        storage.cleanAttempt(candidate, () -> null, () -> fail("no provider call to acknowledge"));
        assertFalse(Files.exists(tree));
    }

    @Test
    void stagesAndParsesOnlyInsideOwnedAttemptDirectory() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        Path directory;
        try (var staged = storage.stage(new ByteArrayInputStream(DocumentTestFiles.pdf(false)), candidate, null))
        {
            directory = temporary.resolve("scratch").resolve(candidate.ownerId().toString())
                .resolve(candidate.instanceId().toString()).resolve(candidate.attemptId().toString());
            assertEquals(directory.resolve("payload.stage"), staged.path());
            assertTrue(Files.exists(directory.resolve("owner.marker")));
            try (var paths = Files.list(directory))
            {
                assertTrue(paths.allMatch(path -> java.util.Set.of("payload.stage", "owner.marker")
                    .contains(path.getFileName().toString())), "Parser scratch must close inside the owned attempt");
            }
        }
        assertFalse(Files.exists(directory.resolve("payload.stage")));
    }

    @Test
    void rejectsLengthMismatchInvalidDataAndTraversalWithoutSourceDiagnostics() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var mismatch = assertThrows(DocumentStorageException.class,
            () -> storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate, 1L));
        assertEquals(DocumentStorageException.Code.LENGTH_MISMATCH, mismatch.code());
        var invalid = assertThrows(DocumentStorageException.class,
            () -> storage.stage(new ByteArrayInputStream("private medical filename".getBytes()), candidate, null));
        assertEquals(DocumentStorageException.Code.INVALID_DOCUMENT, invalid.code());
        assertFalse(invalid.toString().contains("private"));
        assertEquals(null, invalid.getCause());
        assertThrows(DocumentStorageException.class, () -> storage.open(
            new OriginalDocumentStorage.Receipt(OriginalDocumentStorage.Provider.FILESYSTEM, "../secret", null), 0, 1));
        try (var files = Files.walk(temporary))
        {
            assertTrue(files.noneMatch(path -> path.toString().endsWith(".stage")));
        }
    }

    @Test
    void absentLocalOriginalRetainsTheOsFailureWithoutDisclosingItsPath()
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var failure = assertThrows(DocumentStorageException.class, () -> storage.open(candidate.receipt(), 0, 1));
        assertEquals(DocumentStorageException.Code.NOT_FOUND, failure.code());
        var missing = assertInstanceOf(NoSuchFileException.class, failure.originalFailure());
        assertTrue(missing.getFile().contains(candidate.attemptId().toString()));
        assertEquals(null, failure.getCause());
        assertFalse(DocumentFailureProjection.render(failure).contains(candidate.attemptId().toString()));
    }

    @Test
    void interruptedPublicationSetupKeepsItsOriginAndReleasesTheGuardForRecovery() throws Exception
    {
        var validated = new java.util.concurrent.atomic.AtomicBoolean();
        var validator = org.mockito.Mockito.spy(new DocumentUploadValidator());
        org.mockito.Mockito.doAnswer(call ->
        {
            Object result = call.callRealMethod();
            validated.set(true);
            return result;
        }).when(validator).validate(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
        var storage = new FilesystemOriginalDocumentStorage(temporary.resolve("originals"),
            temporary.resolve("scratch"), validator);
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var observer = new DocumentTransferObserver()
        {
            @Override
            public void checkpoint()
            {
                if (validated.get())
                {
                    Thread.currentThread().interrupt();
                }
            }
        };
        try (var logs = com.docukore.support.AuditFailureLogCapture.open())
        {
            var failure = assertThrows(DocumentStorageException.class, () -> storage.stage(
                new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null, observer));
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(DocumentFailureProjection.render(failure).contains("StagedOriginal.publication:"),
                "Expected the interrupted setup, not just the later close");
            logs.event(null, "DOCUMENT_STAGE_CLEANUP_FAILED", "stage=CLOSE_STAGED",
                "attemptId=" + candidate.attemptId(), "StagedOriginal.close:");
        } finally
        {
            Thread.interrupted();
        }
        storage.eraseAfterSettlement(candidate, () -> null, call -> assertEquals(null, call));
        assertFalse(Files.exists(temporary.resolve("scratch").resolve(candidate.ownerId().toString())));
    }

    @Test
    void localPublicationAndErasureRetainOsFailuresWithoutOverwritingOrRemovingForeignContent() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        Path occupied = temporary.resolve("originals").resolve(candidate.key());
        Files.createDirectories(occupied.getParent());
        Files.writeString(occupied, "fictional-existing-content");
        try (var staged = storage.stage(new ByteArrayInputStream(DocumentTestFiles.png()), candidate, null))
        {
            var refused = assertThrows(DocumentStorageException.class, () -> storage.publish(candidate, staged));
            assertInstanceOf(FileAlreadyExistsException.class, refused.originalFailure());
            assertEquals(DocumentStorageException.Code.UNAVAILABLE, refused.code());
            assertEquals(null, refused.getCause());
            assertEquals("fictional-existing-content", Files.readString(occupied));
        }
        Files.delete(occupied);
        Files.createDirectory(occupied);
        Path child = Files.createFile(occupied.resolve("fictional-document.pdf"));
        var refused = assertThrows(DocumentStorageException.class, () -> storage.eraseAfterSettlement(candidate,
            () -> null, call -> assertEquals(null, call)));
        assertInstanceOf(DirectoryNotEmptyException.class, refused.originalFailure());
        assertEquals(DocumentStorageException.Code.UNAVAILABLE, refused.code());
        assertFalse(DocumentFailureProjection.render(refused).contains(candidate.attemptId().toString()));
        assertTrue(Files.exists(child));
    }

    @Test
    void publicationNeverOverwritesAndInvalidRangeIsSanitized() throws Exception
    {
        var storage = storage();
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        byte[] bytes = DocumentTestFiles.png();
        try (var stage = storage.stage(new ByteArrayInputStream(bytes), candidate, null))
        {
            var receipt = storage.publish(candidate, stage);
            assertThrows(DocumentStorageException.class, () -> storage.publish(candidate, stage));
            assertThrows(DocumentStorageException.class, () -> storage.open(receipt, -1, 1));
            assertThrows(DocumentStorageException.class, () -> storage.open(receipt, bytes.length, 1));
        }
    }

    @Test
    void refusesSymlinkedRootWherePlatformSupportsLinks() throws Exception
    {
        Path actual = Files.createDirectory(temporary.resolve("actual"));
        Path link = temporary.resolve("link");
        try
        {
            Files.createSymbolicLink(link, actual);
        } catch (UnsupportedOperationException | java.io.IOException exception)
        {
            org.junit.jupiter.api.Assumptions.abort("Platform does not permit symbolic links");
        }
        assertThrows(DocumentStorageException.class,
            () -> new FilesystemOriginalDocumentStorage(link, temporary.resolve("scratch"),
                new DocumentUploadValidator()));
    }

    private static void assertBusy(Runnable operation)
    {
        var failure = assertThrows(DocumentStorageException.class, operation::run);
        assertEquals(DocumentStorageException.Code.WRITER_BUSY, failure.code());
    }

    private FilesystemOriginalDocumentStorage storage()
    {
        return new FilesystemOriginalDocumentStorage(temporary.resolve("originals"), temporary.resolve("scratch"),
            new DocumentUploadValidator());
    }
}
