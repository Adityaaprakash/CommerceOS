package com.commerceos.catalog.internal.media;

import com.commerceos.catalog.domain.MediaInputPolicy;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.zip.CRC32;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import org.springframework.stereotype.Component;
import org.w3c.dom.NodeList;

/**
 * Bounded, fail-closed TwelveMonkeys-backed image sanitizer verifying binary structure, blocking
 * SVG/HTML/archive/executable polyglots and decompression bombs pre-allocation, normalizing EXIF
 * orientation, stripping all original metadata, and re-encoding clean derivatives.
 */
@Component
public class SafeImageProcessor {

    private static final int MAX_CONCURRENT_PROCESSING = 4;
    private static final HexFormat HEX = HexFormat.of();
    private static final byte[] PNG_SIG = new byte[] {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
    private static final Set<String> DISALLOWED_PREFIXES =
            Set.of("<svg", "<?xml", "<!doctype", "<html", "<script", "%pdf-");

    static {
        ImageIO.setUseCache(false);
    }

    private final Semaphore concurrencyLimiter = new Semaphore(MAX_CONCURRENT_PROCESSING);

    public record SanitizedDerivative(
            byte[] bytes, String contentType, String fileExtension, int width, int height, String sha256Hex) {}

    public static final class UnsafeMediaException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String reasonCode;

        public UnsafeMediaException(String reasonCode, String message) {
            super(message);
            this.reasonCode = reasonCode;
        }

        public String reasonCode() {
            return reasonCode;
        }
    }

    public SanitizedDerivative validateAndSanitize(byte[] rawBytes, String expectedContentType) {
        Objects.requireNonNull(rawBytes, "rawBytes must not be null");
        if (rawBytes.length == 0 || rawBytes.length > MediaInputPolicy.MAX_UPLOAD_BYTES) {
            throw new UnsafeMediaException("SIZE_OUT_OF_BOUNDS", "Uploaded media exceeds permitted byte limit.");
        }
        String normalizedExpected =
                expectedContentType == null ? "" : expectedContentType.trim().toLowerCase(Locale.ROOT);
        rejectDisallowedHeadersAndPolyglotMarkers(rawBytes);

        String detectedType = detectAndValidateContainer(rawBytes);
        if (!normalizedExpected.equals(detectedType)) {
            throw new UnsafeMediaException("MIME_MISMATCH", "Uploaded file bytes do not match declared content type.");
        }

        boolean acquired = concurrencyLimiter.tryAcquire();
        if (!acquired) {
            throw new IllegalStateException("Media processing capacity temporarily busy.");
        }
        try {
            return decodeTransformAndReencode(rawBytes, detectedType);
        } finally {
            concurrencyLimiter.release();
        }
    }

    private static void rejectDisallowedHeadersAndPolyglotMarkers(byte[] rawBytes) {
        if (matchesMagicPrefix(rawBytes, 'M', 'Z')) {
            throw new UnsafeMediaException("EXECUTABLE_REJECTED", "Executable payload rejected.");
        }
        if (matchesMagicPrefix(rawBytes, 'P', 'K', (byte) 3, (byte) 4)) {
            throw new UnsafeMediaException("ARCHIVE_REJECTED", "Archive payload rejected.");
        }
        String head = new String(rawBytes, 0, Math.min(rawBytes.length, 512), StandardCharsets.UTF_8)
                .trim()
                .toLowerCase(Locale.ROOT);
        for (String prefix : DISALLOWED_PREFIXES) {
            if (head.startsWith(prefix)) {
                throw new UnsafeMediaException("ACTIVE_CONTENT_REJECTED", "SVG or active script markup rejected.");
            }
        }
        if (head.contains("<svg") || head.contains("<script")) {
            throw new UnsafeMediaException("ACTIVE_CONTENT_REJECTED", "SVG or active script markup rejected.");
        }
    }

    private static boolean matchesMagicPrefix(byte[] rawBytes, int... bytes) {
        if (rawBytes.length < bytes.length) {
            return false;
        }
        for (int i = 0; i < bytes.length; i++) {
            if ((rawBytes[i] & 0xFF) != (bytes[i] & 0xFF)) {
                return false;
            }
        }
        return true;
    }

    private static String detectAndValidateContainer(byte[] rawBytes) {
        if (startsWithPngSignature(rawBytes)) {
            validatePngStructure(rawBytes);
            return "image/png";
        }
        if (rawBytes.length >= 4
                && (rawBytes[0] & 0xFF) == 0xFF
                && (rawBytes[1] & 0xFF) == 0xD8
                && (rawBytes[2] & 0xFF) == 0xFF) {
            validateJpegStructure(rawBytes);
            return "image/jpeg";
        }
        throw new UnsafeMediaException("UNSUPPORTED_FORMAT", "Uploaded file is not a valid JPEG or PNG image.");
    }

    private static boolean startsWithPngSignature(byte[] b) {
        if (b.length < PNG_SIG.length) {
            return false;
        }
        for (int i = 0; i < PNG_SIG.length; i++) {
            if (b[i] != PNG_SIG[i]) {
                return false;
            }
        }
        return true;
    }

    private static void validatePngStructure(byte[] b) {
        int pos = PNG_SIG.length;
        PngParseState state = new PngParseState();
        while (pos < b.length) {
            pos = processPngChunk(b, pos, state);
            if (state.sawIend) {
                break;
            }
        }
        if (!state.isComplete() || pos != b.length) {
            throw new UnsafeMediaException("POLYGLOT_REJECTED", "Invalid or trailing data detected in PNG container.");
        }
    }

    private static int processPngChunk(byte[] b, int pos, PngParseState state) {
        if (pos + 12 > b.length) {
            throw new UnsafeMediaException("MALFORMED_PNG", "Truncated PNG chunk header.");
        }
        int chunkLen = ByteBuffer.wrap(b, pos, 4).getInt();
        if (chunkLen < 0 || pos + 12L + chunkLen > b.length) {
            throw new UnsafeMediaException("MALFORMED_PNG", "Invalid PNG chunk length.");
        }
        verifyPngChunkCrc(b, pos, chunkLen);
        String chunkType = new String(b, pos + 4, 4, StandardCharsets.US_ASCII);
        recordPngChunk(b, pos, chunkLen, chunkType, state);
        return pos + 12 + chunkLen;
    }

    private static void verifyPngChunkCrc(byte[] b, int pos, int chunkLen) {
        long expectedCrc = ByteBuffer.wrap(b, pos + 8 + chunkLen, 4).getInt() & 0xFFFFFFFFL;
        CRC32 crc = new CRC32();
        crc.update(b, pos + 4, 4 + chunkLen);
        if (crc.getValue() != expectedCrc) {
            throw new UnsafeMediaException("MALFORMED_PNG", "PNG chunk CRC verification failed.");
        }
    }

    private static void recordPngChunk(byte[] b, int pos, int chunkLen, String chunkType, PngParseState state) {
        if (!state.sawIhdr && !"IHDR".equals(chunkType)) {
            throw new UnsafeMediaException("MALFORMED_PNG", "PNG must start with IHDR chunk.");
        }
        switch (chunkType) {
            case "IHDR" -> state.sawIhdr = true;
            case "acTL", "fcTL" ->
                throw new UnsafeMediaException("ANIMATED_IMAGE_REJECTED", "Animated PNG files are not permitted.");
            case "IDAT" -> state.sawIdat = true;
            case "tEXt", "iTXt", "zTXt" -> checkTextPayloadClean(b, pos + 8, chunkLen);
            case "IEND" -> state.sawIend = true;
            default -> {
                // Other ancillary chunks (sRGB, gAMA, pHYs, etc.) are safely discarded during re-encoding.
            }
        }
    }

    private static final class PngParseState {
        private boolean sawIhdr;
        private boolean sawIdat;
        private boolean sawIend;

        private boolean isComplete() {
            return sawIhdr && sawIdat && sawIend;
        }
    }

    private static void validateJpegStructure(byte[] b) {
        int pos = 2;
        JpegParseState state = new JpegParseState();
        while (pos < b.length) {
            pos = advanceToJpegMarkerByte(b, pos);
            int marker = b[pos++] & 0xFF;
            if (marker == 0xD9) {
                if (!state.isComplete() || pos != b.length) {
                    throw new UnsafeMediaException(
                            "POLYGLOT_REJECTED", "Invalid structure or trailing data after JPEG EOI.");
                }
                return;
            }
            if (isStandaloneJpegMarker(marker)) {
                continue;
            }
            pos = processJpegSegment(b, pos, marker, state);
        }
        throw new UnsafeMediaException("MALFORMED_JPEG", "JPEG missing terminating EOI marker.");
    }

    private static int advanceToJpegMarkerByte(byte[] b, int startPos) {
        if ((b[startPos] & 0xFF) != 0xFF) {
            throw new UnsafeMediaException("MALFORMED_JPEG", "Invalid JPEG marker framing.");
        }
        int pos = startPos;
        while (pos < b.length && (b[pos] & 0xFF) == 0xFF) {
            pos++;
        }
        if (pos >= b.length) {
            throw new UnsafeMediaException("MALFORMED_JPEG", "Truncated JPEG marker.");
        }
        return pos;
    }

    private static boolean isStandaloneJpegMarker(int marker) {
        return marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7);
    }

    private static int processJpegSegment(byte[] b, int pos, int marker, JpegParseState state) {
        if (pos + 2 > b.length) {
            throw new UnsafeMediaException("MALFORMED_JPEG", "Truncated JPEG segment length.");
        }
        int segLen = ((b[pos] & 0xFF) << 8) | (b[pos + 1] & 0xFF);
        if (segLen < 2 || pos + segLen > b.length) {
            throw new UnsafeMediaException("MALFORMED_JPEG", "Corrupt JPEG segment length.");
        }
        checkTextPayloadClean(b, pos + 2, Math.min(segLen - 2, 1024));
        if (isSofMarker(marker)) {
            state.sawSof = true;
        }
        int nextPos = pos + segLen;
        if (marker == 0xDA) {
            state.sawSos = true;
            return scanToNextNonRestartMarker(b, nextPos);
        }
        return nextPos;
    }

    private static final class JpegParseState {
        private boolean sawSof;
        private boolean sawSos;

        private boolean isComplete() {
            return sawSof && sawSos;
        }
    }

    private static boolean isSofMarker(int marker) {
        return (marker >= 0xC0 && marker <= 0xC3)
                || (marker >= 0xC5 && marker <= 0xC7)
                || (marker >= 0xC9 && marker <= 0xCB)
                || (marker >= 0xCD && marker <= 0xCF);
    }

    private static int scanToNextNonRestartMarker(byte[] b, int startPos) {
        int pos = startPos;
        while (pos < b.length - 1) {
            if ((b[pos] & 0xFF) == 0xFF) {
                int next = b[pos + 1] & 0xFF;
                if (next != 0x00 && !(next >= 0xD0 && next <= 0xD7) && next != 0xFF) {
                    return pos;
                }
                if (next == 0x00 || (next >= 0xD0 && next <= 0xD7)) {
                    pos += 2;
                    continue;
                }
            }
            pos++;
        }
        return b.length;
    }

    private static void checkTextPayloadClean(byte[] b, int offset, int len) {
        if (len <= 0) {
            return;
        }
        String sample = new String(b, offset, Math.min(len, 512), StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        if (sample.contains("<script") || sample.contains("<svg") || sample.contains("<?php")) {
            throw new UnsafeMediaException("POLYGLOT_REJECTED", "Embedded script markup rejected.");
        }
    }

    private SanitizedDerivative decodeTransformAndReencode(byte[] rawBytes, String contentType) {
        String formatName = "image/jpeg".equals(contentType) ? "jpeg" : "png";
        ImageReader reader = selectApprovedReader(formatName);
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(rawBytes))) {
            if (iis == null) {
                throw new UnsafeMediaException("DECODER_FAILED", "Unable to open image stream.");
            }
            reader.setInput(iis, false, false);
            int numImages = reader.getNumImages(true);
            if (numImages != 1) {
                throw new UnsafeMediaException(
                        "MULTI_FRAME_REJECTED", "Multi-frame or animated images are not permitted.");
            }
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (width < 1
                    || height < 1
                    || width > MediaInputPolicy.MAX_DIMENSION_PX
                    || height > MediaInputPolicy.MAX_DIMENSION_PX
                    || (long) width * (long) height > MediaInputPolicy.MAX_PIXEL_COUNT) {
                throw new UnsafeMediaException(
                        "DIMENSION_LIMIT_EXCEEDED", "Image dimensions exceed allowed safe bounds.");
            }
            int orientation = readExifOrientationSafe(reader);
            BufferedImage decoded = reader.read(0);
            if (decoded == null) {
                throw new UnsafeMediaException("DECODER_FAILED", "Image could not be decoded cleanly.");
            }
            BufferedImage oriented = applyExifOrientation(decoded, orientation);
            BufferedImage cleanCanvas = copyToFreshCanvas(oriented, "png".equals(formatName));
            return encodeCleanDerivative(cleanCanvas, contentType, formatName);
        } catch (IOException ex) {
            throw new UnsafeMediaException("DECODER_FAILED", "Corrupt or unreadable image file.");
        } finally {
            reader.dispose();
        }
    }

    private static ImageReader selectApprovedReader(String formatName) {
        Iterator<ImageReader> readers = ImageIO.getImageReadersByFormatName(formatName);
        ImageReader fallback = null;
        while (readers.hasNext()) {
            ImageReader candidate = readers.next();
            String pluginName = candidate.getOriginatingProvider() == null
                    ? ""
                    : candidate.getOriginatingProvider().getClass().getName();
            if (pluginName.startsWith("com.twelvemonkeys.")) {
                if (fallback != null) {
                    fallback.dispose();
                }
                return candidate;
            }
            if (fallback == null) {
                fallback = candidate;
            } else {
                candidate.dispose();
            }
        }
        if (fallback != null) {
            return fallback;
        }
        throw new IllegalStateException("No ImageIO reader registered for " + formatName);
    }

    private static int readExifOrientationSafe(ImageReader reader) {
        try {
            IIOMetadata metadata = reader.getImageMetadata(0);
            if (metadata == null) {
                return 1;
            }
            String nativeFormat = metadata.getNativeMetadataFormatName();
            if (nativeFormat != null && metadata.getAsTree(nativeFormat) instanceof IIOMetadataNode root) {
                NodeList unknowns = root.getElementsByTagName("unknown");
                for (int i = 0; i < unknowns.getLength(); i++) {
                    if (unknowns.item(i) instanceof IIOMetadataNode node
                            && "225".equals(node.getAttribute("MarkerTag"))
                            && node.getUserObject() instanceof byte[] exifBytes) {
                        int parsed = parseOrientationFromExifBytes(exifBytes);
                        if (parsed >= 1 && parsed <= 8) {
                            return parsed;
                        }
                    }
                }
            }
        } catch (RuntimeException | IOException ignored) {
            // Fall back safely to default orientation 1 when EXIF cannot be parsed.
        }
        return 1;
    }

    static int parseOrientationFromExifBytes(byte[] data) {
        if (!hasValidExifHeader(data)) {
            return 1;
        }
        int tiffStart = 6;
        Boolean endian = detectTiffLittleEndian(data, tiffStart);
        if (endian == null) {
            return 1;
        }
        int ifdPos = tiffStart + readInt32(data, tiffStart + 4, endian);
        if (ifdPos < tiffStart + 8 || ifdPos + 2 > data.length) {
            return 1;
        }
        int count = readUint16(data, ifdPos, endian);
        for (int i = 0; i < count; i++) {
            int entryPos = ifdPos + 2 + (i * 12);
            if (entryPos + 12 > data.length) {
                break;
            }
            if (readUint16(data, entryPos, endian) == 0x0112) {
                return readUint16(data, entryPos + 8, endian);
            }
        }
        return 1;
    }

    private static boolean hasValidExifHeader(byte[] data) {
        return data != null
                && data.length >= 16
                && data[0] == 'E'
                && data[1] == 'x'
                && data[2] == 'i'
                && data[3] == 'f'
                && data[4] == 0
                && data[5] == 0;
    }

    private static Boolean detectTiffLittleEndian(byte[] data, int tiffStart) {
        if (data[tiffStart] == 'I' && data[tiffStart + 1] == 'I') {
            return Boolean.TRUE;
        }
        if (data[tiffStart] == 'M' && data[tiffStart + 1] == 'M') {
            return Boolean.FALSE;
        }
        return null;
    }

    private static int readUint16(byte[] b, int offset, boolean littleEndian) {
        int b0 = b[offset] & 0xFF;
        int b1 = b[offset + 1] & 0xFF;
        return littleEndian ? (b1 << 8) | b0 : (b0 << 8) | b1;
    }

    private static int readInt32(byte[] b, int offset, boolean littleEndian) {
        int b0 = b[offset] & 0xFF;
        int b1 = b[offset + 1] & 0xFF;
        int b2 = b[offset + 2] & 0xFF;
        int b3 = b[offset + 3] & 0xFF;
        return littleEndian ? (b3 << 24) | (b2 << 16) | (b1 << 8) | b0 : (b0 << 24) | (b1 << 16) | (b2 << 8) | b3;
    }

    private static BufferedImage applyExifOrientation(BufferedImage src, int orientation) {
        if (orientation <= 1 || orientation > 8) {
            return src;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        int targetW = orientation >= 5 ? h : w;
        int targetH = orientation >= 5 ? w : h;
        AffineTransform tx = buildOrientationTransform(orientation, w, h);
        int imageType = src.getColorModel().hasAlpha() ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB;
        BufferedImage dst = new BufferedImage(targetW, targetH, imageType);
        Graphics2D g2d = dst.createGraphics();
        try {
            g2d.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2d.drawImage(src, tx, null);
        } finally {
            g2d.dispose();
        }
        return dst;
    }

    private static AffineTransform buildOrientationTransform(int orientation, int w, int h) {
        AffineTransform tx = new AffineTransform();
        switch (orientation) {
            case 2 -> {
                tx.scale(-1.0, 1.0);
                tx.translate(-w, 0);
            }
            case 3 -> {
                tx.translate(w, h);
                tx.rotate(Math.PI);
            }
            case 4 -> {
                tx.scale(1.0, -1.0);
                tx.translate(0, -h);
            }
            case 5 -> {
                tx.rotate(-Math.PI / 2);
                tx.scale(-1.0, 1.0);
            }
            case 6 -> {
                tx.translate(h, 0);
                tx.rotate(Math.PI / 2);
            }
            case 7 -> {
                tx.scale(-1.0, 1.0);
                tx.translate(-h, 0);
                tx.translate(0, w);
                tx.rotate(3 * Math.PI / 2);
            }
            case 8 -> {
                tx.translate(0, w);
                tx.rotate(3 * Math.PI / 2);
            }
            default -> {
                // Identity transform for orientation 1
            }
        }
        return tx;
    }

    private static BufferedImage copyToFreshCanvas(BufferedImage src, boolean allowAlpha) {
        int type = (allowAlpha && src.getColorModel().hasAlpha())
                ? BufferedImage.TYPE_INT_ARGB
                : BufferedImage.TYPE_INT_RGB;
        BufferedImage clean = new BufferedImage(src.getWidth(), src.getHeight(), type);
        Graphics2D g = clean.createGraphics();
        try {
            if (type == BufferedImage.TYPE_INT_RGB) {
                g.setColor(java.awt.Color.WHITE);
                g.fillRect(0, 0, src.getWidth(), src.getHeight());
            }
            g.drawImage(src, 0, 0, null);
        } finally {
            g.dispose();
        }
        return clean;
    }

    private static SanitizedDerivative encodeCleanDerivative(
            BufferedImage cleanImage, String contentType, String formatName) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName(formatName);
        if (!writers.hasNext()) {
            throw new IllegalStateException("No ImageIO writer registered for " + formatName);
        }
        ImageWriter writer = writers.next();
        ByteArrayOutputStream out = new ByteArrayOutputStream(16_384);
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            ImageWriteParam writeParam = writer.getDefaultWriteParam();
            if ("jpeg".equals(formatName) && writeParam.canWriteCompressed()) {
                writeParam.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                writeParam.setCompressionQuality(0.85f);
            }
            writer.write(null, new IIOImage(cleanImage, null, null), writeParam);
            ios.flush();
        } finally {
            writer.dispose();
        }
        byte[] outputBytes = out.toByteArray();
        if (outputBytes.length == 0 || outputBytes.length > MediaInputPolicy.MAX_UPLOAD_BYTES) {
            throw new UnsafeMediaException("OUTPUT_TOO_LARGE", "Processed derivative exceeded safe byte bounds.");
        }
        String ext = "jpeg".equals(formatName) ? "jpg" : "png";
        return new SanitizedDerivative(
                outputBytes, contentType, ext, cleanImage.getWidth(), cleanImage.getHeight(), sha256Hex(outputBytes));
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }
}
