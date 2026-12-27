package com.commerceos.platformops.internal.notification;

import com.commerceos.platformops.internal.notification.CommerceOrderNotificationContextService.HydratedNotificationContext;
import com.commerceos.platformops.internal.notification.NotificationEventMappingPolicy.Action;
import com.commerceos.platformops.internal.notification.NotificationEventMappingPolicy.NotificationMappingDecision;
import com.commerceos.platformops.internal.notification.NotificationIdentityPolicy.RecipientIdentity;
import com.commerceos.platformops.internal.notification.TransactionalEmailTemplateRenderer.RenderedEmail;
import com.commerceos.platformops.internal.notification.VerifiedPlatformSenderResolver.VerifiedSender;
import com.commerceos.shared.notification.EmailDispatchRequest;
import com.commerceos.shared.outbox.OutboxClaim;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * Composes validated, sanitized, deduplicated transactional email dispatch payloads from
 * commerce outbox claims by uniting platform verified {@code From} enforcement, validated
 * merchant {@code Reply-To}, PII-minimized recipient identities, and versioned rendering.
 */
@Service
public class TransactionalNotificationComposer {

    private final NotificationEventMappingPolicy mappingPolicy;
    private final VerifiedPlatformSenderResolver senderResolver;
    private final CommerceOrderNotificationContextService contextService;
    private final NotificationIdentityPolicy identityPolicy;
    private final TransactionalEmailTemplateRenderer templateRenderer;

    public TransactionalNotificationComposer(
            NotificationEventMappingPolicy mappingPolicy,
            VerifiedPlatformSenderResolver senderResolver,
            CommerceOrderNotificationContextService contextService,
            NotificationIdentityPolicy identityPolicy,
            TransactionalEmailTemplateRenderer templateRenderer) {
        this.mappingPolicy = Objects.requireNonNull(mappingPolicy, "mappingPolicy must not be null");
        this.senderResolver = Objects.requireNonNull(senderResolver, "senderResolver must not be null");
        this.contextService = Objects.requireNonNull(contextService, "contextService must not be null");
        this.identityPolicy = Objects.requireNonNull(identityPolicy, "identityPolicy must not be null");
        this.templateRenderer = Objects.requireNonNull(templateRenderer, "templateRenderer must not be null");
    }

    public Optional<ComposedNotification> composeFromClaim(OutboxClaim claim) {
        Objects.requireNonNull(claim, "claim must not be null");
        Optional<NotificationMappingDecision> decisionOpt = mappingPolicy.resolve(claim);
        if (decisionOpt.isEmpty()) {
            return Optional.empty();
        }
        NotificationMappingDecision decision = decisionOpt.get();
        if (decision.action() == Action.SUPPRESS_INTERNAL) {
            return Optional.of(ComposedNotification.suppressInternal());
        }

        VerifiedSender verifiedSender = senderResolver.resolveVerifiedFrom();
        HydratedNotificationContext context =
                contextService.loadForCommerceEvent(claim.tenantId(), decision, verifiedSender.fromAddress());
        if (!context.eligibleForDelivery()) {
            String reason = context.testOrder()
                    ? "TEST_ORDER"
                    : (context.anonymized() ? "CUSTOMER_ANONYMIZED" : "RECIPIENT_UNAVAILABLE");
            return Optional.of(
                    ComposedNotification.skip(reason, verifiedSender.fromAddress(), context.replyToDomain()));
        }

        RecipientIdentity recipientIdentity =
                identityPolicy.deriveEmailRecipient(claim.tenantId(), context.recipientEmail());
        String dedupKey = identityPolicy.buildDedupKey(
                decision.templateKey(),
                decision.logicalAggregateType(),
                decision.logicalAggregateId(),
                recipientIdentity.recipientRef());

        RenderedEmail rendered =
                templateRenderer.render(decision.templateKey(), decision.templateVersion(), context.templateModel());

        Map<String, Object> safeVariables = new LinkedHashMap<>();
        safeVariables.put("orderDisplayNumber", context.templateModel().orderDisplayNumber());
        safeVariables.put("templateVersion", rendered.templateVersion());
        if (context.templateModel().documentNumber() != null) {
            safeVariables.put("documentNumber", context.templateModel().documentNumber());
        }

        return Optional.of(new ComposedNotification(
                CompositionOutcome.READY,
                null,
                decision.templateKey().key(),
                decision.templateVersion(),
                dedupKey,
                recipientIdentity,
                verifiedSender.fromAddress(),
                verifiedSender.fromName(),
                context.replyToAddress(),
                context.replyToDomain(),
                context.recipientEmail(),
                rendered,
                safeVariables));
    }

    public EmailDispatchRequest toDispatchRequest(
            ComposedNotification composed, String providerIdempotencyKey, String correlationId) {
        Objects.requireNonNull(composed, "composed must not be null");
        if (composed.outcome() != CompositionOutcome.READY) {
            throw new IllegalStateException("Cannot build EmailDispatchRequest when outcome=" + composed.outcome());
        }
        return new EmailDispatchRequest(
                composed.templateKey(),
                composed.recipientEmail(),
                composed.fromAddress(),
                composed.fromName(),
                composed.replyToAddress(),
                composed.rendered().subject(),
                composed.rendered().textBody(),
                composed.rendered().htmlBody(),
                providerIdempotencyKey,
                correlationId,
                composed.safeVariables());
    }

    public enum CompositionOutcome {
        READY,
        SUPPRESS_INTERNAL,
        SKIP
    }

    public record ComposedNotification(
            CompositionOutcome outcome,
            String skipReasonCode,
            String templateKey,
            int templateVersion,
            String dedupKey,
            RecipientIdentity recipientIdentity,
            String fromAddress,
            String fromName,
            String replyToAddress,
            String replyToDomain,
            String recipientEmail,
            RenderedEmail rendered,
            Map<String, Object> safeVariables) {

        static ComposedNotification suppressInternal() {
            return new ComposedNotification(
                    CompositionOutcome.SUPPRESS_INTERNAL,
                    "SUPPRESSED_INTERNAL",
                    null,
                    0,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    Map.of());
        }

        static ComposedNotification skip(String reasonCode, String fromAddress, String replyToDomain) {
            return new ComposedNotification(
                    CompositionOutcome.SKIP,
                    reasonCode,
                    null,
                    0,
                    null,
                    null,
                    fromAddress,
                    null,
                    null,
                    replyToDomain,
                    null,
                    null,
                    Map.of());
        }
    }
}
