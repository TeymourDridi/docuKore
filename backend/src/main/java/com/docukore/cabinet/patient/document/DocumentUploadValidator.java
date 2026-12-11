package com.docukore.cabinet.patient.document;

import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.io.RandomAccessReadBufferedFile;
import org.apache.pdfbox.io.ScratchFile;
import org.apache.pdfbox.pdfparser.PDFParser;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.FileImageInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;

/** Inspects seekable protected originals without retaining the original bytes or full-size raster in memory. */
public final class DocumentUploadValidator
{
    /** Exact PNG format signature. */
    private static final byte[] PNG = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};

    synchronized String validate(Path file, Path scratchDirectory)
    {
        if (file == null || scratchDirectory == null || !scratchDirectory.equals(file.getParent())
            || !Files.isDirectory(scratchDirectory, LinkOption.NOFOLLOW_LINKS)
            || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
        {
            throw ProtectedDocumentFiles.unavailable();
        }
        try
        {
            ProtectedDocumentFiles.checkPath(scratchDirectory, file);
        } catch (IOException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        }
        try (var input = new RandomAccessFile(file.toFile(), "r"))
        {
            byte[] header = new byte[(int) Math.min(8, input.length())];
            input.readFully(header);
            if (header.length >= 5 && new String(header, 0, 5, java.nio.charset.StandardCharsets.US_ASCII)
                .equals("%PDF-"))
            {
                validatePdf(file, scratchDirectory);
                return "application/pdf";
            }
            if (Arrays.equals(header, PNG))
            {
                validatePng(input);
                validateImage(file, "png");
                return "image/png";
            }
            if (header.length >= 3 && (header[0] & 255) == 255 && (header[1] & 255) == 216
                && (header[2] & 255) == 255)
            {
                validateImage(file, "JPEG");
                return "image/jpeg";
            }
            throw invalid();
        } catch (DocumentStorageException exception)
        {
            throw exception;
        } catch (IOException | RuntimeException exception)
        {
            throw new DocumentStorageException(DocumentStorageException.Code.INVALID_DOCUMENT, exception);
        }
    }

    private static void validatePng(RandomAccessFile input) throws IOException
    {
        input.seek(PNG.length);
        byte[] buffer = new byte[64 * 1024];
        boolean first = true;
        boolean data = false;
        while (input.getFilePointer() < input.length())
        {
            long length = Integer.toUnsignedLong(input.readInt());
            byte[] type = new byte[4];
            input.readFully(type);
            var crc = new java.util.zip.CRC32();
            crc.update(type);
            String chunk = new String(type, java.nio.charset.StandardCharsets.US_ASCII);
            if (first && (!"IHDR".equals(chunk) || length != 13)
                || length > input.length() - input.getFilePointer() - 4)
            {
                throw invalid();
            }
            first = false;
            data |= "IDAT".equals(chunk);
            for (long remaining = length; remaining > 0;)
            {
                int count = (int) Math.min(buffer.length, remaining);
                input.readFully(buffer, 0, count);
                crc.update(buffer, 0, count);
                remaining -= count;
            }
            if (crc.getValue() != Integer.toUnsignedLong(input.readInt()))
            {
                throw invalid();
            }
            if ("IEND".equals(chunk))
            {
                if (length != 0 || !data)
                {
                    throw invalid();
                }
                return;
            }
        }
        throw invalid();
    }

    private static void validatePdf(Path file, Path scratchDirectory) throws IOException
    {
        // Construct outside PDFBox's cache factory: a factory IOException silently selects its memory-only fallback.
        try (var scratch = parserScratch(scratchDirectory); var source = new RandomAccessReadBufferedFile(file))
        {
            var parser = new PDFParser(source, "", null, null, () -> scratch);
            try (var document = parser.parse(false))
            {
                document.getNumberOfPages();
            }
        } catch (InvalidPasswordException exception)
        {
            // The parser reached a real encryption dictionary. Password-protected originals remain admissible.
        }
    }

    private static ScratchFile parserScratch(Path directory)
    {
        try
        {
            return new ScratchFile(MemoryUsageSetting.setupTempFileOnly().setTempDir(directory.toFile()));
        } catch (IOException | SecurityException exception)
        {
            throw ProtectedDocumentFiles.unavailable(exception);
        }
    }

    private static void validateImage(Path file, String expected) throws IOException
    {
        try (var input = new FileImageInputStream(file.toFile()))
        {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext())
            {
                throw invalid();
            }
            ImageReader reader = readers.next();
            try
            {
                if (!reader.getFormatName().equalsIgnoreCase(expected))
                {
                    throw invalid();
                }
                reader.setInput(input, false, false);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0)
                {
                    throw invalid();
                }
                // Decode the complete encoded stream into a bounded sampled raster; never reject large dimensions.
                var parameters = reader.getDefaultReadParam();
                parameters.setSourceSubsampling(Math.max(1, (width - 1) / 128 + 1),
                    Math.max(1, (height - 1) / 128 + 1), 0, 0);
                boolean[] warning = {false};
                reader.addIIOReadWarningListener((source, message) -> warning[0] = true);
                var image = reader.read(0, parameters);
                if (image == null || warning[0])
                {
                    throw invalid();
                }
                image.flush();
            } finally
            {
                reader.dispose();
            }
        }
    }

    private static DocumentStorageException invalid()
    {
        return new DocumentStorageException(DocumentStorageException.Code.INVALID_DOCUMENT);
    }
}
