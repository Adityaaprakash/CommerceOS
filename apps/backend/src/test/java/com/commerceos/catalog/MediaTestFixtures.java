package com.commerceos.catalog;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.CRC32;
import javax.imageio.ImageIO;

/**
 * Binary media fixture generators for real ClamAV, TwelveMonkeys, polyglot, EXIF stripping,
 * and dimension-bomb verification.
 */
public final class MediaTestFixtures {

    // Base64 of the standard 68-byte EICAR AV test payload so no literal pattern rests on disk.
    private static final String EICAR_B64 =
            "WDVPIVAlQEFQWzRcUFpYNTQoUF4pN0NDKTd9JEVJQ0FSLVNUQU5EQVJELUFOVElWSVJVUy1URVNULUZJTEUhJEgrSCo=";

    private MediaTestFixtures() {}

    public static byte[] validJpeg(int width, int height) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(24, 96, 168));
            g.fillRect(0, 0, width, height);
            g.setColor(new Color(230, 190, 40));
            g.fillRect(0, 0, Math.max(1, width / 2), Math.max(1, height / 2));
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(img, "jpeg", out)) {
            throw new IllegalStateException("JPEG writer missing");
        }
        return out.toByteArray();
    }

    public static byte[] validPng(int width, int height) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(16, 128, 84, 220));
            g.fillRect(0, 0, width, height);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(img, "png", out)) {
            throw new IllegalStateException("PNG writer missing");
        }
        return out.toByteArray();
    }

    public static byte[] jpegWithExifOrientationAndComment(int width, int height, int orientation, String commentText)
            throws IOException {
        byte[] baseJpeg = validJpeg(width, height);
        byte[] app1Segment = buildExifOrientationApp1(orientation);
        byte[] comSegment = buildJpegCommentSegment(commentText);

        ByteArrayOutputStream out = new ByteArrayOutputStream(baseJpeg.length + app1Segment.length + comSegment.length);
        out.write(baseJpeg, 0, 2); // SOI FF D8
        out.write(app1Segment);
        out.write(comSegment);
        out.write(baseJpeg, 2, baseJpeg.length - 2);
        return out.toByteArray();
    }

    public static byte[] pngWithTextChunk(int width, int height, String keyword, String text) throws IOException {
        byte[] basePng = validPng(width, height);
        byte[] textPayload = (keyword + "\0" + text).getBytes(StandardCharsets.ISO_8859_1);
        byte[] chunk = new byte[12 + textPayload.length];
        ByteBuffer.wrap(chunk, 0, 4).putInt(textPayload.length);
        byte[] type = "tEXt".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(type, 0, chunk, 4, 4);
        System.arraycopy(textPayload, 0, chunk, 8, textPayload.length);
        CRC32 crc = new CRC32();
        crc.update(chunk, 4, 4 + textPayload.length);
        ByteBuffer.wrap(chunk, 8 + textPayload.length, 4).putInt((int) crc.getValue());

        int iendOffset = basePng.length - 12;
        ByteArrayOutputStream out = new ByteArrayOutputStream(basePng.length + chunk.length);
        out.write(basePng, 0, iendOffset);
        out.write(chunk);
        out.write(basePng, iendOffset, 12);
        return out.toByteArray();
    }

    public static byte[] pngDimensionBombHeader(int width, int height) throws IOException {
        byte[] valid = validPng(16, 16);
        byte[] tampered = valid.clone();
        // Overwrite width/height inside IHDR (bytes 16..23) and recompute IHDR CRC cleanly.
        ByteBuffer.wrap(tampered, 16, 4).putInt(width);
        ByteBuffer.wrap(tampered, 20, 4).putInt(height);
        CRC32 crc = new CRC32();
        crc.update(tampered, 12, 17); // "IHDR" (4) + 13 data bytes
        ByteBuffer.wrap(tampered, 29, 4).putInt((int) crc.getValue());
        return tampered;
    }

    public static byte[] jpegPolyglotWithTrailingHtml() throws IOException {
        byte[] jpeg = validJpeg(32, 32);
        byte[] html = "<html><script>alert(1)</script></html>".getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[jpeg.length + html.length];
        System.arraycopy(jpeg, 0, combined, 0, jpeg.length);
        System.arraycopy(html, 0, combined, jpeg.length, html.length);
        return combined;
    }

    public static byte[] eicarPayload() {
        return Base64.getDecoder().decode(EICAR_B64);
    }

    private static byte[] buildExifOrientationApp1(int orientation) {
        // APP1 marker + length + "Exif\0\0" + Little-endian TIFF header + 1 IFD0 entry for Orientation (0x0112)
        byte[] tiffAndIfd = new byte[26];
        tiffAndIfd[0] = 'I';
        tiffAndIfd[1] = 'I';
        tiffAndIfd[2] = 0x2A;
        tiffAndIfd[3] = 0x00;
        tiffAndIfd[4] = 0x08; // IFD0 at offset 8
        tiffAndIfd[8] = 0x01; // 1 directory entry
        tiffAndIfd[10] = 0x12; // Tag 0x0112 LE
        tiffAndIfd[11] = 0x01;
        tiffAndIfd[12] = 0x03; // Type SHORT
        tiffAndIfd[14] = 0x01; // Count 1
        tiffAndIfd[18] = (byte) (orientation & 0xFF);

        int segLen = 2 + 6 + tiffAndIfd.length;
        byte[] seg = new byte[2 + segLen];
        seg[0] = (byte) 0xFF;
        seg[1] = (byte) 0xE1;
        seg[2] = (byte) ((segLen >> 8) & 0xFF);
        seg[3] = (byte) (segLen & 0xFF);
        System.arraycopy("Exif\0\0".getBytes(StandardCharsets.US_ASCII), 0, seg, 4, 6);
        System.arraycopy(tiffAndIfd, 0, seg, 10, tiffAndIfd.length);
        return seg;
    }

    private static byte[] buildJpegCommentSegment(String comment) {
        byte[] msg = comment.getBytes(StandardCharsets.UTF_8);
        int segLen = 2 + msg.length;
        byte[] seg = new byte[2 + segLen];
        seg[0] = (byte) 0xFF;
        seg[1] = (byte) 0xFE;
        seg[2] = (byte) ((segLen >> 8) & 0xFF);
        seg[3] = (byte) (segLen & 0xFF);
        System.arraycopy(msg, 0, seg, 4, msg.length);
        return seg;
    }
}
