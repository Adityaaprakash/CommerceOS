package com.commerceos.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import com.commerceos.tenancy.application.DnsTxtResolverPort.DnsLookupStatus;
import com.commerceos.tenancy.application.DnsTxtResolverPort.DnsTxtLookupResult;
import com.commerceos.tenancy.internal.dns.JndiDnsTxtResolverAdapter;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for RFC 1035 TXT record chunk reassembly, escaping, bounds checks, and safe
 * non-shell handling in {@link JndiDnsTxtResolverAdapter}.
 */
class DnsTxtResolverUnitTests {

    @Test
    void parsesSingleAndFragmentedMultiChunkTxtRecordsSafely() {
        assertThat(JndiDnsTxtResolverAdapter.parseTxtRecordAttribute("cos-verify-v1-abc"))
                .isEqualTo("cos-verify-v1-abc");
        assertThat(JndiDnsTxtResolverAdapter.parseTxtRecordAttribute("\"cos-verify-v1-abc\""))
                .isEqualTo("cos-verify-v1-abc");
        assertThat(JndiDnsTxtResolverAdapter.parseTxtRecordAttribute("\"cos-verify-\" \"v1-\" \"abc123\""))
                .isEqualTo("cos-verify-v1-abc123");
        assertThat(JndiDnsTxtResolverAdapter.parseTxtRecordAttribute("\"a\\\"b\\\\c\""))
                .isEqualTo("a\"b\\c");
        assertThat(JndiDnsTxtResolverAdapter.parseTxtRecordAttribute("   ")).isEmpty();
        assertThat(JndiDnsTxtResolverAdapter.parseTxtRecordAttribute(null)).isNull();
    }

    @Test
    void rejectsOversizedTxtValuesAndBlankRecordNames() {
        String oversized = "\"" + "a".repeat(513) + "\"";
        assertThat(JndiDnsTxtResolverAdapter.parseTxtRecordAttribute(oversized)).isNull();
        assertThat(JndiDnsTxtResolverAdapter.parseTxtRecordAttribute("a".repeat(512)))
                .hasSize(512);

        JndiDnsTxtResolverAdapter adapter = new JndiDnsTxtResolverAdapter();
        DnsTxtLookupResult blank = adapter.lookupTxtRecords("   ");
        assertThat(blank.status()).isEqualTo(DnsLookupStatus.NOT_FOUND);
        assertThat(blank.txtValues()).isEmpty();

        DnsTxtLookupResult tooLong = adapter.lookupTxtRecords("a".repeat(254));
        assertThat(tooLong.status()).isEqualTo(DnsLookupStatus.NOT_FOUND);
    }
}
