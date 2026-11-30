package com.commerceos.tenancy.internal.notification;

import com.commerceos.tenancy.application.SystemRole;
import java.time.Instant;
import java.util.UUID;

/**
 * Outbound port for dispatching staff invitation emails strictly using a configured trusted
 * merchant-dashboard origin. Never logs raw invitation tokens or embeds them in generic outbox logs.
 */
public interface StaffInvitationEmailPort {

    record StaffInvitationEmail(
            UUID tenantId,
            String tenantSlug,
            String tenantName,
            UUID invitationId,
            String recipientEmail,
            SystemRole systemRole,
            String actionUrl,
            String rawToken,
            Instant expiresAt,
            String correlationId) {
        @Override
        public String toString() {
            return "StaffInvitationEmail[tenantId=" + tenantId + ", invitationId=" + invitationId + ", role="
                    + systemRole + ", token=[REDACTED], actionUrl=[REDACTED]]";
        }
    }

    boolean dispatchInvitation(StaffInvitationEmail message);
}
