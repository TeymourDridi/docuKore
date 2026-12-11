package com.docukore.cabinet.patient.document;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises real parsers, encrypted PDF acceptance, short reads and bounded streaming. */
class DocumentUploadValidatorTest
{
    /** Isolated fictional parser fixture root. */
    @TempDir
    Path temporary;

    @Test
    void recognizesActualPdfEncryptedPdfJpegAndPng() throws Exception
    {
        var validator = new DocumentUploadValidator();
        for (boolean encrypted : new boolean[]{false, true})
        {
            Path path = temporary.resolve("document-" + encrypted);
            Files.write(path, DocumentTestFiles.pdf(encrypted));
            assertEquals("application/pdf", validator.validate(path, temporary));
        }
        for (String format : new String[]{"png", "jpeg"})
        {
            Path path = temporary.resolve(format);
            Files.write(path, DocumentTestFiles.image(format));
            assertEquals("image/" + format, validator.validate(path, temporary));
        }
    }

    @Test
    void refusesMissingOrUnrelatedScratchRatherThanFallingBack() throws Exception
    {
        Path directory = Files.createDirectory(temporary.resolve("attempt"));
        Path file = Files.write(directory.resolve("payload.stage"), DocumentTestFiles.pdf(false));
        var validator = new DocumentUploadValidator();
        assertEquals(DocumentStorageException.Code.UNAVAILABLE,
            assertThrows(DocumentStorageException.class, () -> validator.validate(file, null)).code());
        assertEquals(DocumentStorageException.Code.UNAVAILABLE,
            assertThrows(DocumentStorageException.class, () -> validator.validate(file, temporary)).code());
        Files.delete(file);
        Files.delete(directory);
        assertEquals(DocumentStorageException.Code.UNAVAILABLE,
            assertThrows(DocumentStorageException.class, () -> validator.validate(file, directory)).code());
        assertTrue(Files.notExists(directory));
    }

    @Test
    void rejectsTruncatedOrForgedFormats() throws Exception
    {
        var validator = new DocumentUploadValidator();
        for (byte[] bytes : new byte[][]{
            "%PDF-1.7\nforged\n%%EOF".getBytes(),
            new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, 0},
            java.util.Arrays.copyOf(DocumentTestFiles.png(), 32),
            new byte[0]})
        {
            Path path = temporary.resolve(UUID.randomUUID().toString());
            Files.write(path, bytes);
            assertThrows(DocumentStorageException.class, () -> validator.validate(path, temporary));
        }
    }

    @Test
    void acceptsLargeDimensionsWithoutRasterSizedToSource() throws Exception
    {
        Path path = temporary.resolve("wide-fictional.png");
        Files.write(path, DocumentTestFiles.widePng(100_000_000));
        assertEquals("image/png", new DocumentUploadValidator().validate(path, temporary));
    }

    @Test
    void rejectsPngCrcCorruptionBeyondFormatMagic() throws Exception
    {
        byte[] bytes = DocumentTestFiles.png();
        bytes[bytes.length - 5] ^= 1;
        Path path = temporary.resolve("crc-fictional.png");
        Files.write(path, bytes);
        assertThrows(DocumentStorageException.class, () -> new DocumentUploadValidator().validate(path, temporary));
    }

    @Test
    void uncheckedSourceFailureIsNotMistakenForAClinicalFenceDenial() throws Exception
    {
        var storage = new FilesystemOriginalDocumentStorage(temporary.resolve("originals"),
            temporary.resolve("scratch"), new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        var original = new IllegalStateException("private-source-canary");
        var broken = new FilterInputStream(new ByteArrayInputStream(DocumentTestFiles.png()))
        {
            @Override
            public int read(byte[] bytes, int offset, int length)
            {
                throw original;
            }
        };
        var failure = assertThrows(DocumentStorageException.class, () -> storage.stage(broken, candidate, null));
        assertEquals(DocumentStorageException.Code.UNAVAILABLE, failure.code());
        assertSame(original, failure.originalFailure());
        assertEquals(null, failure.getCause());
        assertTrue(Files.notExists(temporary.resolve("scratch").resolve(candidate.ownerId().toString())));
    }

    @Test
    void streamsLargeOriginalWithSmallReadsAndCleansPartialIoFailure() throws Exception
    {
        var storage = new FilesystemOriginalDocumentStorage(temporary.resolve("originals"),
            temporary.resolve("scratch"), new DocumentUploadValidator());
        var candidate = storage.prepare(UUID.randomUUID(), UUID.randomUUID());
        byte[] header = DocumentTestFiles.png();
        long total = 80L * 1024 * 1024;
        InputStream synthetic = new InputStream()
        {
            /** Position in the incrementally generated fictional original. */
            private long position;

            @Override
            public int read()
            {
                if (position >= total)
                {
                    return -1;
                }
                return position < header.length ? header[(int) position++] & 255 : padding();
            }

            private int padding()
            {
                position++;
                return 0;
            }

            @Override
            public int read(byte[] buffer, int offset, int length)
            {
                assertTrue(length <= 64 * 1024, "Transport must not request whole-original buffers");
                if (position >= total)
                {
                    return -1;
                }
                int count = (int) Math.min(Math.min(length, 3071), total - position);
                for (int index = 0; index < count; index++)
                {
                    buffer[offset + index] = (byte) read();
                }
                return count;
            }
        };
        try (var staged = storage.stage(synthetic, candidate, total))
        {
            assertEquals(total, staged.size());
            assertEquals("image/png", staged.mediaType());
        }
        var original = new IOException("private-source-canary");
        var broken = new FilterInputStream(new ByteArrayInputStream(header))
        {
            @Override
            public int read(byte[] bytes, int offset, int length) throws IOException
            {
                throw original;
            }
        };
        var failure = assertThrows(DocumentStorageException.class, () -> storage.stage(broken, candidate, null));
        assertSame(original, failure.originalFailure());
        assertEquals("Document storage is unavailable", failure.getMessage());
        assertEquals(null, failure.getCause());
        try (var paths = Files.walk(temporary))
        {
            assertTrue(paths.noneMatch(path -> path.toString().endsWith(".stage")));
        }
    }
}
