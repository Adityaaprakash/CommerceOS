package com.commerceos.platformops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.isolation.IsolationTestSupport;
import com.commerceos.platformops.internal.notification.MerchantReplyToResolver;
import com.commerceos.platformops.internal.notification.NotificationEventMappingPolicy;
import com.commerceos.platformops.internal.notification.NotificationEventMappingPolicy.Action;
import com.commerceos.platformops.internal.notification.NotificationIdentityPolicy;
import com.commerceos.platformops.internal.notification.NotificationProperties;
import com.commerceos.platformops.internal.notification.NotificationStartupValidator;
import com.commerceos.platformops.internal.notification.NotificationTemplateKey;
import com.commerceos.platformops.internal.notification.TransactionalEmailTemplateRenderer;
import com.commerceos.platformops.internal.notification.TransactionalEmailTemplateRenderer.RenderedEmail;
import com.commerceos.platformops.internal.notification.TransactionalEmailTemplateRenderer.TemplateLineItem;
import com.commerceos.platformops.internal.notification.TransactionalEmailTemplateRenderer.TemplateModel;
import com.commerceos.platformops.internal.notification.VerifiedPlatformSenderResolver;
import com.commerceos.shared.notification.EmailDeliveryException;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.notification.EmailFailureClassification;
import com.commerceos.shared.outbox.OutboxClaim;
import com.commerceos.shared.outbox.OutboxHandlingException;
import com.commerceos.shared.outbox.OutboxScope;
import com.commerceos.tenancy.application.TenantDirectory;
import com.commerceos.tenancy.application.TenantModels.PublicTenantProfile;
import com.commerceos.tenancy.application.TenantModels.TenantStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

class NotificationPolicyAndRenderingUnitTests {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final NotificationEventMappingPolicy mappingPolicy = new NotificationEventMappingPolicy(jsonMapper);
    private final TransactionalEmailTemplateRenderer renderer = new TransactionalEmailTemplateRenderer();

    @Test
    void mapsSupportedCommerceEventsSuppressesInternalDuplicatesAndLeavesUnknownUnclaimed() {
        UUID tenantId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();

        var orderConfirmed =
                mappingPolicy.resolve(claim(tenantId, "orders.confirmed.v1", "{\"orderId\":\"" + orderId + "\"}"));
        assertThat(orderConfirmed).isPresent();
        assertThat(orderConfirmed.get().action()).isEqualTo(Action.SEND_EMAIL);
        assertThat(orderConfirmed.get().templateKey()).isEqualTo(NotificationTemplateKey.ORDER_CONFIRMED);
        assertThat(orderConfirmed.get().logicalAggregateType()).isEqualTo("ORDER");
        assertThat(orderConfirmed.get().logicalAggregateId()).isEqualTo(orderId.toString());

        var paymentCaptured =
                mappingPolicy.resolve(claim(tenantId, "payments.captured.v1", "{\"orderId\":\"" + orderId + "\"}"));
        assertThat(paymentCaptured).isPresent();
        assertThat(paymentCaptured.get().action()).isEqualTo(Action.SEND_EMAIL);
        assertThat(paymentCaptured.get().templateKey()).isEqualTo(NotificationTemplateKey.ORDER_CONFIRMED);
        assertThat(paymentCaptured.get().logicalAggregateType()).isEqualTo("ORDER");
        assertThat(paymentCaptured.get().logicalAggregateId()).isEqualTo(orderId.toString());

        var exchangeConfirmation = mappingPolicy.resolve(claim(
                tenantId,
                "orders.confirmed.v1",
                "{\"orderId\":\"" + orderId + "\",\"exchangeId\":\"" + UUID.randomUUID() + "\"}"));
        assertThat(exchangeConfirmation).isPresent();
        assertThat(exchangeConfirmation.get().action()).isEqualTo(Action.SUPPRESS_INTERNAL);

        assertThat(mappingPolicy.supportsEventType("orders.created.v1", 1)).isTrue();
        assertThat(mappingPolicy
                        .resolve(claim(tenantId, "orders.created.v1", "{\"orderId\":\"" + orderId + "\"}"))
                        .get()
                        .action())
                .isEqualTo(Action.SUPPRESS_INTERNAL);
        assertThat(mappingPolicy
                        .resolve(claim(tenantId, "RETURN_RESTOCKED.v1", "{\"orderId\":\"" + orderId + "\"}"))
                        .get()
                        .action())
                .isEqualTo(Action.SUPPRESS_INTERNAL);

        UUID refundId = UUID.randomUUID();
        var codImmediateRefund = mappingPolicy.resolve(claim(
                tenantId,
                "payments.refund_initiated.v1",
                "{\"refundId\":\"" + refundId + "\",\"orderId\":\"" + orderId + "\",\"status\":\"SUCCEEDED\"}"));
        assertThat(codImmediateRefund).isPresent();
        assertThat(codImmediateRefund.get().templateKey()).isEqualTo(NotificationTemplateKey.REFUND_COMPLETED);

        var dispatched = mappingPolicy.resolve(claim(
                tenantId,
                "fulfilment.shipment.dispatched.v1",
                "{\"shipmentId\":\"" + UUID.randomUUID() + "\",\"orderId\":\"" + orderId + "\"}"));
        assertThat(dispatched.get().templateKey()).isEqualTo(NotificationTemplateKey.SHIPMENT_DISPATCHED);

        var creditNote = mappingPolicy.resolve(claim(
                tenantId,
                "orders.credit_note_issued.v1",
                "{\"creditNoteId\":\"" + UUID.randomUUID() + "\",\"orderId\":\"" + orderId + "\"}"));
        assertThat(creditNote.get().templateKey()).isEqualTo(NotificationTemplateKey.CREDIT_NOTE_ISSUED);

        assertThat(mappingPolicy.supportsEventType("unknown.custom.event.v1", 1))
                .isFalse();
        assertThat(mappingPolicy.resolve(claim(tenantId, "unknown.custom.event.v1", "{}")))
                .isEmpty();
    }

    @Test
    void rendererEscapesHtmlStripsControlCharsFormatsExactPaiseAndRejectsUnsupportedVersion() {
        TemplateModel model = new TemplateModel(
                "<script>alert(1)</script> Artisan Roasters",
                "support@roasters.example",
                "+919999999999",
                "Asha \"Buyer\" <tag>",
                "ORD-2026-00042\r\nBcc: evil@attacker.test",
                null,
                129900L,
                "PREPAID",
                null,
                null,
                null,
                null,
                "https://shop.roasters.example/track?order=ORD-2026-00042",
                List.of(new TemplateLineItem("Single Origin Beans <b>250g</b>", 2, 129900L)));

        RenderedEmail rendered = renderer.render(NotificationTemplateKey.ORDER_CONFIRMED, 1, model);
        assertThat(rendered.templateKey()).isEqualTo("order.confirmed");
        assertThat(rendered.templateVersion()).isEqualTo(1);
        assertThat(rendered.subject()).doesNotContain("\r").doesNotContain("\n");
        assertThat(rendered.htmlBody())
                .contains("&lt;script&gt;alert(1)&lt;&#x2F;script&gt;")
                .contains("Asha &quot;Buyer&quot; &lt;tag&gt;")
                .contains("Single Origin Beans &lt;b&gt;250g&lt;&#x2F;b&gt;")
                .contains("INR 1,299.00")
                .doesNotContain("<script>")
                .doesNotContain("jersey");
        assertThat(rendered.textBody()).contains("INR 1,299.00").contains("https://shop.roasters.example/track");

        assertThatThrownBy(() -> renderer.render(NotificationTemplateKey.ORDER_CONFIRMED, 2, model))
                .isInstanceOf(OutboxHandlingException.class)
                .satisfies(ex ->
                        assertThat(((OutboxHandlingException) ex).terminal()).isTrue());

        assertThatThrownBy(() -> new EmailDispatchRequest(
                        "order.confirmed",
                        "buyer@example.com\r\nBcc: steal@example.com",
                        "noreply@commerceos.example",
                        "CommerceOS",
                        "support@store.example",
                        "Subject",
                        "text",
                        "html",
                        "idem-1",
                        "corr-1",
                        Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void verifiedSenderEnforcesPlatformOwnershipAndProdFailClosedValidation() {
        NotificationProperties props = new NotificationProperties(
                IsolationTestSupport.randomSecretBase64(),
                new NotificationProperties.SenderProperties("noreply@mail.commerceos.in", "CommerceOS", true),
                null);
        MockEnvironment prodEnv = new MockEnvironment();
        prodEnv.setActiveProfiles("prod", "api");
        VerifiedPlatformSenderResolver resolver = new VerifiedPlatformSenderResolver(props, prodEnv);

        VerifiedPlatformSenderResolver.VerifiedSender sender = resolver.resolveVerifiedFrom();
        assertThat(sender.fromAddress()).isEqualTo("noreply@mail.commerceos.in");
        assertThat(sender.verified()).isTrue();

        assertThatThrownBy(() -> resolver.resolveVerifiedFrom("rogue@merchant.example"))
                .isInstanceOf(EmailDeliveryException.class)
                .satisfies(ex -> {
                    EmailDeliveryException ede = (EmailDeliveryException) ex;
                    assertThat(ede.classification()).isEqualTo(EmailFailureClassification.PERMANENT);
                    assertThat(ede.errorCode()).isEqualTo("SENDER_OVERRIDE_FORBIDDEN");
                });

        NotificationProperties unverifiedProps = new NotificationProperties(
                IsolationTestSupport.randomSecretBase64(),
                new NotificationProperties.SenderProperties("noreply@mail.commerceos.in", "CommerceOS", false),
                null);
        NotificationStartupValidator unverifiedValidator = new NotificationStartupValidator(unverifiedProps, prodEnv);
        assertThatThrownBy(unverifiedValidator::afterPropertiesSet).isInstanceOf(IllegalStateException.class);

        VerifiedPlatformSenderResolver unverifiedResolver =
                new VerifiedPlatformSenderResolver(unverifiedProps, prodEnv);
        assertThatThrownBy(unverifiedResolver::resolveVerifiedFrom)
                .isInstanceOf(EmailDeliveryException.class)
                .satisfies(ex ->
                        assertThat(((EmailDeliveryException) ex).errorCode()).isEqualTo("PLATFORM_SENDER_UNVERIFIED"));

        NotificationProperties reservedDomainProps = new NotificationProperties(
                IsolationTestSupport.randomSecretBase64(),
                new NotificationProperties.SenderProperties("noreply@commerceos.example", "CommerceOS", true),
                null);
        assertThatThrownBy(new NotificationStartupValidator(reservedDomainProps, prodEnv)::afterPropertiesSet)
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void merchantReplyToSanitizesAndIsolatesAcrossTenants() {
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();
        TenantDirectory directory = Mockito.mock(TenantDirectory.class);
        Mockito.when(directory.findPublicTenantProfile(tenantA))
                .thenReturn(Optional.of(new PublicTenantProfile(
                        tenantA,
                        "store-a",
                        "Store A",
                        "Store A Pvt",
                        "help@store-a.com",
                        null,
                        null,
                        null,
                        TenantStatus.ACTIVE,
                        true)));
        Mockito.when(directory.findPublicTenantProfile(tenantB))
                .thenReturn(Optional.of(new PublicTenantProfile(
                        tenantB,
                        "store-b",
                        "Store B",
                        "Store B Pvt",
                        "bad\r\nReply-To: evil@attacker.com",
                        null,
                        null,
                        null,
                        TenantStatus.ACTIVE,
                        true)));

        MerchantReplyToResolver resolver = new MerchantReplyToResolver(directory);
        var replyA = resolver.resolveForCurrentTenant(tenantA, "noreply@mail.commerceos.in");
        assertThat(replyA.replyToAddress()).isEqualTo("help@store-a.com");
        assertThat(replyA.replyToDomain()).isEqualTo("store-a.com");

        var replyB = resolver.resolveForCurrentTenant(tenantB, "noreply@mail.commerceos.in");
        assertThat(replyB.replyToAddress()).isNull();
        assertThat(replyB.replyToDomain()).isNull();
    }

    @Test
    void notificationIdentityPolicyMinimizesPiiAndComputesStableTenantScopedDedupKey() {
        NotificationProperties props = new NotificationProperties(
                IsolationTestSupport.randomSecretBase64(),
                new NotificationProperties.SenderProperties("noreply@commerceos.example", "CommerceOS", false),
                null);
        NotificationIdentityPolicy policy = new NotificationIdentityPolicy(props);
        UUID tenantA = UUID.randomUUID();
        UUID tenantB = UUID.randomUUID();

        var idA1 = policy.deriveEmailRecipient(tenantA, "Alice.Shopper@Example.com");
        var idA2 = policy.deriveEmailRecipient(tenantA, "alice.shopper@example.com ");
        var idB = policy.deriveEmailRecipient(tenantB, "alice.shopper@example.com");

        assertThat(idA1.recipientRef()).startsWith("email-hmac:").doesNotContain("alice.shopper");
        assertThat(idA1.recipientRef()).isEqualTo(idA2.recipientRef());
        assertThat(idA1.recipientRef()).isNotEqualTo(idB.recipientRef());
        assertThat(idA1.maskedHint()).isEqualTo("a***@example.com");

        String dedupOrder =
                policy.buildDedupKey(NotificationTemplateKey.ORDER_CONFIRMED, "ORDER", "ord-1", idA1.recipientRef());
        String dedupCapture =
                policy.buildDedupKey(NotificationTemplateKey.ORDER_CONFIRMED, "ORDER", "ord-1", idA2.recipientRef());
        assertThat(dedupOrder).isEqualTo(dedupCapture);
    }

    private static OutboxClaim claim(UUID tenantId, String eventType, String payloadJson) {
        return new OutboxClaim(
                UUID.randomUUID(),
                OutboxScope.TENANT,
                tenantId,
                UUID.randomUUID(),
                "Order",
                UUID.randomUUID().toString(),
                1L,
                eventType,
                1,
                payloadJson,
                1,
                5,
                UUID.randomUUID(),
                Instant.now().plusSeconds(30));
    }
}
