package com.docukore.cabinet.patient.document;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** Generates exclusively fictional, small valid format fixtures. */
final class DocumentTestFiles
{
    private DocumentTestFiles()
    {
    }

    static byte[] png() throws IOException
    {
        return image("png");
    }

    static byte[] image(String format) throws IOException
    {
        var image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        var output = new ByteArrayOutputStream();
        ImageIO.write(image, format, output);
        return output.toByteArray();
    }

    static byte[] widePng(int width) throws IOException
    {
        var output = new ByteArrayOutputStream();
        output.write(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10});
        var header = new ByteArrayOutputStream();
        var data = new java.io.DataOutputStream(header);
        data.writeInt(width);
        data.writeInt(1);
        data.write(new byte[]{1, 0, 0, 0, 0});
        chunk(output, "IHDR", header.toByteArray());
        var compressed = new ByteArrayOutputStream();
        try (var zip = new java.util.zip.DeflaterOutputStream(compressed))
        {
            zip.write(0);
            byte[] zeros = new byte[8192];
            for (long remaining = ((long) width + 7) / 8; remaining > 0;)
            {
                int count = (int) Math.min(remaining, zeros.length);
                zip.write(zeros, 0, count);
                remaining -= count;
            }
        }
        chunk(output, "IDAT", compressed.toByteArray());
        chunk(output, "IEND", new byte[0]);
        return output.toByteArray();
    }

    private static void chunk(ByteArrayOutputStream output, String name, byte[] bytes) throws IOException
    {
        var data = new java.io.DataOutputStream(output);
        byte[] type = name.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        data.writeInt(bytes.length);
        data.write(type);
        data.write(bytes);
        var crc = new java.util.zip.CRC32();
        crc.update(type);
        crc.update(bytes);
        data.writeInt((int) crc.getValue());
    }

    static byte[] pdf(boolean encrypted) throws IOException
    {
        try (var document = new PDDocument())
        {
            document.addPage(new PDPage());
            if (encrypted)
            {
                document.protect(new StandardProtectionPolicy("fictional-owner", "fictional-user",
                    new AccessPermission()));
            }
            var output = new ByteArrayOutputStream();
            document.save(output);
            return output.toByteArray();
        }
    }
}
