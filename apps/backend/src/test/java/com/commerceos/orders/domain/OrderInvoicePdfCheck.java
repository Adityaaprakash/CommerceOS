package com.commerceos.orders.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.isolation.TenantIsolationSuite;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Test helper verifying PostgreSQL {@code protect_invoice_financial_immutability} trigger and
 * recoverable operational {@code pdf_status = 'FAILED'} transitions inside tenant TXs.
 */
public final class OrderInvoicePdfCheck {

    private OrderInvoicePdfCheck() {}

    public static void markInvoicePdfFailedInTx(
            TenantIsolationSuite suite, JdbcClient jdbcClient, UUID tenantId, UUID invoiceId) {
        suite.executeInTrustedTenantTx(tenantId, () -> {
            int updated = jdbcClient
                    .sql("UPDATE public.invoices SET pdf_status = 'FAILED', object_key = NULL, "
                            + "pdf_last_error = 'Simulated S3 outage', version = version + 1 "
                            + "WHERE tenant_id = :tid AND id = :id")
                    .param("tid", tenantId)
                    .param("id", invoiceId)
                    .update();
            assertThat(updated).isEqualTo(1);
            return null;
        });
    }

    public static void assertInvoiceFinancialImmutabilityTrigger(
            TenantIsolationSuite suite, JdbcClient jdbcClient, UUID tenantId, UUID invoiceId) {
        assertThatThrownBy(() -> suite.executeInTrustedTenantTx(
                        tenantId,
                        () -> jdbcClient
                                .sql("UPDATE public.invoices SET grand_total_paise = grand_total_paise + 100 "
                                        + "WHERE tenant_id = :tid AND id = :id")
                                .param("tid", tenantId)
                                .param("id", invoiceId)
                                .update()))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("immutable");

        assertThatThrownBy(() -> suite.executeInTrustedTenantTx(
                        tenantId,
                        () -> jdbcClient
                                .sql("DELETE FROM public.invoices WHERE tenant_id = :tid AND id = :id")
                                .param("tid", tenantId)
                                .param("id", invoiceId)
                                .update()))
                .isInstanceOf(DataAccessException.class);
    }
}
