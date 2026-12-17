package com.commerceos.platformops.internal.exports;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/**
 * Centralized RFC 4180 + spreadsheet formula-safe CSV serializer used across every supported
 * merchant export category.
 *
 * <p>Target spreadsheet import policy (Microsoft Excel, LibreOffice Calc, Google Sheets):
 * <ul>
 *   <li>Untrusted textual fields starting with {@code =}, {@code +}, {@code -}, {@code @},
 *       {@code |}, leading control/tab/CR/LF/format characters, leading whitespace followed by a
 *       formula character, or full-width/Unicode formula equivalents ({@code ＝}, {@code ＋},
 *       {@code －}, {@code ＠}, {@code ｜}, {@code ﹢}, {@code ﹣}, {@code ﹦}, {@code −}) are
 *       neutralized by prepending a single ASCII apostrophe ({@code '}).</li>
 *   <li>Trusted typed numeric and exact {@link BigDecimal} monetary fields preserve negative
 *       signs (such as {@code -25000} paise or {@code -250.00} INR) without apostrophe prefixing so
 *       spreadsheet numeric reconciliation remains exact.</li>
 *   <li>All cells containing commas, double quotes, tabs, CR, LF, leading/trailing whitespace, or
 *       leading apostrophes are enclosed in RFC 4180 double quotes with internal {@code "} doubled
 *       to {@code ""}, preventing cell or row boundary injection.</li>
 * </ul>
 */
public final class FormulaSafeCsvSerializer {

    public static final String CSV_CONTENT_TYPE = "text/csv; charset=utf-8";
    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.UTF_8);
    private static final HexFormat HEX = HexFormat.of();

    private FormulaSafeCsvSerializer() {}

    public enum CellKind {
        UNTRUSTED_TEXT,
        TRUSTED_CODE,
        SIGNED_INTEGER,
        EXACT_DECIMAL,
        BOOLEAN
    }

    public record CsvCell(CellKind kind, String rawValue) {

        public CsvCell {
            Objects.requireNonNull(kind, "kind must not be null");
        }

        public static CsvCell untrustedText(String value) {
            return new CsvCell(CellKind.UNTRUSTED_TEXT, value);
        }

        public static CsvCell trustedCode(String value) {
            if (value == null || value.isEmpty()) {
                return new CsvCell(CellKind.TRUSTED_CODE, "");
            }
            if (requiresFormulaNeutralization(value)) {
                throw new IllegalArgumentException(
                        "trustedCode cannot start with formula/control prefix; use untrustedText instead");
            }
            return new CsvCell(CellKind.TRUSTED_CODE, value);
        }

        public static CsvCell signedLong(long value) {
            return new CsvCell(CellKind.SIGNED_INTEGER, Long.toString(value));
        }

        public static CsvCell signedInt(int value) {
            return new CsvCell(CellKind.SIGNED_INTEGER, Integer.toString(value));
        }

        public static CsvCell exactInrFromPaise(long paise) {
            String plain = BigDecimal.valueOf(paise, 2)
                    .setScale(2, RoundingMode.UNNECESSARY)
                    .toPlainString();
            return new CsvCell(CellKind.EXACT_DECIMAL, plain);
        }

        public static CsvCell bool(boolean value) {
            return new CsvCell(CellKind.BOOLEAN, Boolean.toString(value));
        }
    }

    public record SerializedCsvArtifact(byte[] utf8Bytes, int dataRowCount, long byteSize, String sha256Hex) {}

    public static final class ExportLimitExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final String errorCode;

        public ExportLimitExceededException(String errorCode, String message) {
            super(message);
            this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        }

        public String errorCode() {
            return errorCode;
        }
    }

    public static String neutralizeUntrustedText(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String sanitized = raw.replace("\u0000", "");
        if (sanitized.isEmpty()) {
            return "";
        }
        return requiresFormulaNeutralization(sanitized) ? "'" + sanitized : sanitized;
    }

    public static boolean requiresFormulaNeutralization(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        int firstCp = value.codePointAt(0);
        if (isControlOrLineBreakOrFormat(firstCp) || isFormulaTriggerCodePoint(firstCp)) {
            return true;
        }
        int idx = 0;
        int len = value.length();
        while (idx < len) {
            int cp = value.codePointAt(idx);
            if (!isIgnorableLeadingSpaceOrFormat(cp)) {
                return isFormulaTriggerCodePoint(cp) || isControlOrLineBreakOrFormat(cp);
            }
            idx += Character.charCount(cp);
        }
        return false;
    }

    public static String serializeCell(CsvCell cell) {
        Objects.requireNonNull(cell, "cell must not be null");
        String effective = switch (cell.kind()) {
            case UNTRUSTED_TEXT -> neutralizeUntrustedText(cell.rawValue());
            case TRUSTED_CODE, SIGNED_INTEGER, EXACT_DECIMAL, BOOLEAN -> cell.rawValue() == null ? "" : cell.rawValue();
        };
        return quoteRfc4180IfNeeded(effective, cell.kind() == CellKind.UNTRUSTED_TEXT);
    }

    public static String serializeRow(List<CsvCell> cells) {
        Objects.requireNonNull(cells, "cells must not be null");
        StringBuilder sb = new StringBuilder(cells.size() * 16);
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(serializeCell(cells.get(i)));
        }
        return sb.toString();
    }

    public static BoundedCsvWriter newBoundedWriter(List<String> headers, int maxRows, long maxBytes) {
        return new BoundedCsvWriter(headers, maxRows, maxBytes);
    }

    private static final java.util.Set<Integer> FORMULA_TRIGGER_CODE_POINTS = java.util.Set.of(
            (int) '=',
            (int) '+',
            (int) '-',
            (int) '@',
            (int) '|',
            (int) '\uFF1D', // Fullwidth Equals Sign ＝
            (int) '\uFF0B', // Fullwidth Plus Sign ＋
            (int) '\uFF0D', // Fullwidth Hyphen-Minus －
            (int) '\uFF20', // Fullwidth Commercial At ＠
            (int) '\uFF5C', // Fullwidth Vertical Line ｜
            (int) '\uFE62', // Small Plus Sign ﹢
            (int) '\uFE63', // Small Hyphen-Minus ﹣
            (int) '\uFE66', // Small Equals Sign ﹦
            (int) '\u2212'); // Unicode Minus Sign −

    /**
     * Strict RFC 4180 CSV parser supporting embedded quotes, commas, and CR/LF inside quoted cells,
     * used to verify cell-boundary preservation across synthetic adversarial payloads.
     */
    public static List<List<String>> parseRfc4180Records(String csv) {
        Objects.requireNonNull(csv, "csv must not be null");
        if (csv.isEmpty()) {
            return List.of();
        }
        Rfc4180ParserState state = new Rfc4180ParserState();
        int i = 0;
        int len = csv.length();
        while (i < len) {
            i = state.advance(csv, i, len);
        }
        return state.finish();
    }

    private static String quoteRfc4180IfNeeded(String value, boolean untrusted) {
        if (value.isEmpty() || !requiresRfc4180Quoting(value, untrusted)) {
            return value;
        }
        return wrapAndEscapeQuotes(value);
    }

    private static boolean requiresRfc4180Quoting(String value, boolean untrusted) {
        if (untrusted && value.startsWith("'")) {
            return true;
        }
        if (Character.isWhitespace(value.charAt(0)) || Character.isWhitespace(value.charAt(value.length() - 1))) {
            return true;
        }
        return containsCsvDelimiterOrQuote(value);
    }

    private static boolean containsCsvDelimiterOrQuote(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ',' || c == '"' || c == '\r' || c == '\n' || c == '\t') {
                return true;
            }
        }
        return false;
    }

    private static String wrapAndEscapeQuotes(String value) {
        StringBuilder quoted = new StringBuilder(value.length() + 4);
        quoted.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') {
                quoted.append("\"\"");
            } else {
                quoted.append(c);
            }
        }
        quoted.append('"');
        return quoted.toString();
    }

    private static boolean isFormulaTriggerCodePoint(int cp) {
        return FORMULA_TRIGGER_CODE_POINTS.contains(cp);
    }

    private static final class Rfc4180ParserState {
        private final List<List<String>> rows = new ArrayList<>();
        private final List<String> currentRow = new ArrayList<>();
        private final StringBuilder currentCell = new StringBuilder();
        private boolean inQuotes;

        private int advance(String csv, int idx, int len) {
            if (inQuotes) {
                return advanceQuoted(csv, idx, len);
            }
            return advanceUnquoted(csv, idx, len);
        }

        private int advanceQuoted(String csv, int idx, int len) {
            char c = csv.charAt(idx);
            if (c != '"') {
                currentCell.append(c);
                return idx + 1;
            }
            if (idx + 1 < len && csv.charAt(idx + 1) == '"') {
                currentCell.append('"');
                return idx + 2;
            }
            inQuotes = false;
            return idx + 1;
        }

        private int advanceUnquoted(String csv, int idx, int len) {
            char c = csv.charAt(idx);
            if (c == '"') {
                inQuotes = true;
                return idx + 1;
            }
            if (c == ',') {
                flushCell();
                return idx + 1;
            }
            if (c == '\r' || c == '\n') {
                flushRow();
                return (c == '\r' && idx + 1 < len && csv.charAt(idx + 1) == '\n') ? idx + 2 : idx + 1;
            }
            currentCell.append(c);
            return idx + 1;
        }

        private void flushCell() {
            currentRow.add(currentCell.toString());
            currentCell.setLength(0);
        }

        private void flushRow() {
            flushCell();
            rows.add(List.copyOf(currentRow));
            currentRow.clear();
        }

        private List<List<String>> finish() {
            if (inQuotes) {
                throw new IllegalArgumentException("Unterminated quoted cell in CSV");
            }
            if (!currentRow.isEmpty() || currentCell.length() > 0) {
                flushRow();
            }
            return List.copyOf(rows);
        }
    }

    private static boolean isControlOrLineBreakOrFormat(int cp) {
        if (cp == '\t' || cp == '\r' || cp == '\n') {
            return true;
        }
        int type = Character.getType(cp);
        return type == Character.CONTROL || type == Character.FORMAT;
    }

    private static boolean isIgnorableLeadingSpaceOrFormat(int cp) {
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.getType(cp) == Character.FORMAT;
    }

    public static final class BoundedCsvWriter {

        private final int columnCount;
        private final int maxRows;
        private final long maxBytes;
        private final ByteArrayOutputStream buffer;
        private final MessageDigest sha256;
        private int dataRowCount;

        private BoundedCsvWriter(List<String> headers, int maxRows, long maxBytes) {
            Objects.requireNonNull(headers, "headers must not be null");
            if (headers.isEmpty()) {
                throw new IllegalArgumentException("CSV headers must not be empty");
            }
            if (maxRows < 1) {
                throw new IllegalArgumentException("maxRows must be positive");
            }
            if (maxBytes < 64L) {
                throw new IllegalArgumentException("maxBytes must be at least 64 bytes");
            }
            this.columnCount = headers.size();
            this.maxRows = maxRows;
            this.maxBytes = maxBytes;
            this.buffer = new ByteArrayOutputStream(4096);
            this.sha256 = newSha256();
            List<CsvCell> headerCells =
                    headers.stream().map(CsvCell::trustedCode).toList();
            appendEncodedLine(serializeRow(headerCells));
        }

        public void writeRow(List<CsvCell> cells) {
            Objects.requireNonNull(cells, "cells must not be null");
            if (cells.size() != columnCount) {
                throw new IllegalArgumentException(
                        "Expected " + columnCount + " CSV columns but received " + cells.size());
            }
            if (dataRowCount >= maxRows) {
                throw new ExportLimitExceededException(
                        "ROW_LIMIT_EXCEEDED", "Export exceeded configured row limit of " + maxRows + " rows.");
            }
            appendEncodedLine(serializeRow(cells));
            dataRowCount++;
        }

        public SerializedCsvArtifact finish() {
            byte[] bytes = buffer.toByteArray();
            return new SerializedCsvArtifact(bytes, dataRowCount, bytes.length, HEX.formatHex(sha256.digest()));
        }

        private void appendEncodedLine(String line) {
            byte[] lineBytes = line.getBytes(StandardCharsets.UTF_8);
            long projected = (long) buffer.size() + lineBytes.length + CRLF.length;
            if (projected > maxBytes) {
                throw new ExportLimitExceededException(
                        "SIZE_LIMIT_EXCEEDED", "Export exceeded configured size limit of " + maxBytes + " bytes.");
            }
            buffer.write(lineBytes, 0, lineBytes.length);
            buffer.write(CRLF, 0, CRLF.length);
            sha256.update(lineBytes);
            sha256.update(CRLF);
        }

        private static MessageDigest newSha256() {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException("SHA-256 unavailable", ex);
            }
        }
    }
}
