package com.commerceos.platformops.exports;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.BoundedCsvWriter;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.CsvCell;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.ExportLimitExceededException;
import com.commerceos.platformops.internal.exports.FormulaSafeCsvSerializer.SerializedCsvArtifact;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Unit verification of centralized RFC 4180 + formula-safe CSV serialization across mandatory
 * synthetic formula-injection payloads, whitespace/control/Unicode prefixes, embedded delimiters
 * and line breaks, typed negative server-generated financial amounts, and row/byte bounds.
 */
class FormulaSafeCsvSerializerUnitTests {

    @Test
    void neutralizesMandatoryFormulaPayloadsLeadingWhitespaceControlAndFullWidthVariants() {
        List<String> dangerousPayloads = List.of(
                "=SUM(1,2)",
                "+1+1",
                "-1+2",
                "@SUM(1,2)",
                "=HYPERLINK(\"https://example.com\",\"example\")",
                "|'/c calc'!A0",
                "   =SUM(1,2)",
                "  +1+1",
                "\u00A0-1+2",
                "\t=SUM(1,2)",
                "\r+1+1",
                "\n-1+2",
                "\r\n@SUM(1,2)",
                "\u200B=SUM(1,2)",
                "\uFF1DSUM(1,2)",
                "\uFF0B1+1",
                "\uFF0D1+2",
                "\uFF20SUM(1,2)",
                "\u2212100");

        BoundedCsvWriter writer = FormulaSafeCsvSerializer.newBoundedWriter(
                List.of("row_index", "untrusted_label", "net_sales_paise", "net_sales_inr"), 100, 1024 * 64);

        for (int i = 0; i < dangerousPayloads.size(); i++) {
            writer.writeRow(List.of(
                    CsvCell.signedInt(i),
                    CsvCell.untrustedText(dangerousPayloads.get(i)),
                    CsvCell.signedLong(-25_050L),
                    CsvCell.exactInrFromPaise(-25_050L)));
        }

        SerializedCsvArtifact artifact = writer.finish();
        assertThat(artifact.dataRowCount()).isEqualTo(dangerousPayloads.size());
        assertThat(artifact.sha256Hex()).hasSize(64);

        String csv = new String(artifact.utf8Bytes(), StandardCharsets.UTF_8);
        List<List<String>> parsed = FormulaSafeCsvSerializer.parseRfc4180Records(csv);
        assertThat(parsed).hasSize(dangerousPayloads.size() + 1);
        assertThat(parsed.getFirst())
                .containsExactly("row_index", "untrusted_label", "net_sales_paise", "net_sales_inr");

        for (int i = 0; i < dangerousPayloads.size(); i++) {
            List<String> row = parsed.get(i + 1);
            assertThat(row).hasSize(4);
            assertThat(row.get(0)).isEqualTo(Integer.toString(i));
            assertThat(row.get(1)).startsWith("'");
            assertThat(row.get(1)).isEqualTo("'" + dangerousPayloads.get(i));
            // Legitimate negative server-generated numbers remain unprefixed numeric values.
            assertThat(row.get(2)).isEqualTo("-25050");
            assertThat(row.get(3)).isEqualTo("-250.50");
        }
    }

    @Test
    void preservesCellBoundariesForEmbeddedCommasQuotesNewlinesUnicodeAndEmptyValues() {
        BoundedCsvWriter writer =
                FormulaSafeCsvSerializer.newBoundedWriter(List.of("sku", "title", "notes", "amount_inr"), 50, 32_768);

        writer.writeRow(List.of(
                CsvCell.untrustedText("SKU-KA-01, \"Limited\""),
                CsvCell.untrustedText("कांचीपुरम सिल्क साड़ी — Festive\nEdition\r\nLine 3, \"Gold\""),
                CsvCell.untrustedText(""),
                CsvCell.exactInrFromPaise(199_900L)));
        writer.writeRow(List.of(
                CsvCell.untrustedText(null),
                CsvCell.untrustedText("Normal Cotton Kurta - Indigo"),
                CsvCell.untrustedText("a,b\n=SUM(1,2)"),
                CsvCell.exactInrFromPaise(0L)));

        SerializedCsvArtifact artifact = writer.finish();
        List<List<String>> parsed =
                FormulaSafeCsvSerializer.parseRfc4180Records(new String(artifact.utf8Bytes(), StandardCharsets.UTF_8));

        assertThat(parsed).hasSize(3);
        assertThat(parsed.get(1))
                .containsExactly(
                        "SKU-KA-01, \"Limited\"",
                        "कांचीपुरम सिल्क साड़ी — Festive\nEdition\r\nLine 3, \"Gold\"",
                        "",
                        "1999.00");
        assertThat(parsed.get(2)).containsExactly("", "Normal Cotton Kurta - Indigo", "a,b\n=SUM(1,2)", "0.00");
    }

    @Test
    void enforcesBoundedRowAndByteLimitsDeterministically() {
        BoundedCsvWriter rowLimited = FormulaSafeCsvSerializer.newBoundedWriter(List.of("code", "qty"), 2, 16_384);
        rowLimited.writeRow(List.of(CsvCell.trustedCode("A"), CsvCell.signedInt(1)));
        rowLimited.writeRow(List.of(CsvCell.trustedCode("B"), CsvCell.signedInt(2)));
        assertThatThrownBy(() -> rowLimited.writeRow(List.of(CsvCell.trustedCode("C"), CsvCell.signedInt(3))))
                .isInstanceOf(ExportLimitExceededException.class)
                .satisfies(ex -> assertThat(((ExportLimitExceededException) ex).errorCode())
                        .isEqualTo("ROW_LIMIT_EXCEEDED"));

        BoundedCsvWriter sizeLimited =
                FormulaSafeCsvSerializer.newBoundedWriter(List.of("code", "description"), 100, 80L);
        assertThatThrownBy(() ->
                        sizeLimited.writeRow(List.of(CsvCell.trustedCode("A"), CsvCell.untrustedText("x".repeat(90)))))
                .isInstanceOf(ExportLimitExceededException.class)
                .satisfies(ex -> assertThat(((ExportLimitExceededException) ex).errorCode())
                        .isEqualTo("SIZE_LIMIT_EXCEEDED"));

        assertThatThrownBy(() -> CsvCell.trustedCode("=BAD_TRUSTED")).isInstanceOf(IllegalArgumentException.class);
    }
}
