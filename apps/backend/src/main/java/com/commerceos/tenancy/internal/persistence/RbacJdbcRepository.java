package com.commerceos.tenancy.internal.persistence;

import com.commerceos.shared.tenancy.TenantTransactionExecutor;
import com.commerceos.tenancy.application.MembershipModels.InvitationStatus;
import com.commerceos.tenancy.application.MembershipModels.MembershipRecord;
import com.commerceos.tenancy.application.MembershipModels.MembershipStatus;
import com.commerceos.tenancy.application.MembershipModels.MerchantWorkspaceLookupRow;
import com.commerceos.tenancy.application.MembershipModels.StaffInvitationLookupRow;
import com.commerceos.tenancy.application.MembershipModels.StaffInvitationRecord;
import com.commerceos.tenancy.application.PermissionPolicy;
import com.commerceos.tenancy.application.SystemRole;
import com.commerceos.tenancy.application.WorkspacePermission;
import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.core.support.AbstractSqlTypeValue;
import org.springframework.stereotype.Repository;

/**
 * JDBC repository for tenant-scoped {@code memberships} and {@code staff_invitations}
 * protected by PostgreSQL {@code FORCE ROW LEVEL SECURITY}, plus {@code rls_lookup_owner}
 * {@code SECURITY DEFINER} pre-tenant membership and invitation lookups.
 */
@Repository
public class RbacJdbcRepository {

    private final JdbcClient jdbcClient;
    private final TenantTransactionExecutor tenantTxExecutor;

    public RbacJdbcRepository(JdbcClient jdbcClient, TenantTransactionExecutor tenantTxExecutor) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient must not be null");
        this.tenantTxExecutor = Objects.requireNonNull(tenantTxExecutor, "tenantTxExecutor must not be null");
    }

    public List<MerchantWorkspaceLookupRow> listMerchantMembershipsViaLookupFn(UUID merchantUserId) {
        if (merchantUserId == null) {
            return List.of();
        }
        return jdbcClient
                .sql("""
                        SELECT tenant_id, slug, name, system_role, extra_permissions, status
                        FROM public.list_merchant_memberships(:merchantUserId)
                        """)
                .param("merchantUserId", merchantUserId)
                .query(RbacJdbcRepository::mapLookupRow)
                .list();
    }

    public Optional<StaffInvitationLookupRow> resolveStaffInvitationViaLookupFn(String tokenHash) {
        if (tokenHash == null || tokenHash.isBlank()) {
            return Optional.empty();
        }
        return jdbcClient
                .sql("""
                        SELECT tenant_id, invitation_id, email, system_role, expires_at
                        FROM public.resolve_staff_invitation(:tokenHash)
                        """)
                .param("tokenHash", tokenHash)
                .query((rs, rowNum) -> new StaffInvitationLookupRow(
                        rs.getObject("tenant_id", UUID.class),
                        rs.getObject("invitation_id", UUID.class),
                        rs.getString("email"),
                        SystemRole.valueOf(rs.getString("system_role")),
                        rs.getObject("expires_at", OffsetDateTime.class).toInstant()))
                .optional();
    }

    public Optional<MembershipRecord> findMembershipByUserAndTenant(UUID tenantId, UUID merchantUserId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, merchant_user_id, system_role, extra_permissions,
                               status, invited_by, revoked_by, revoked_at, version, created_at, updated_at
                        FROM public.memberships
                        WHERE tenant_id = :tenantId AND merchant_user_id = :merchantUserId
                        """)
                .param("tenantId", tenantId)
                .param("merchantUserId", merchantUserId)
                .query(RbacJdbcRepository::mapMembership)
                .optional();
    }

    public Optional<MembershipRecord> lockMembershipById(UUID tenantId, UUID membershipId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, merchant_user_id, system_role, extra_permissions,
                               status, invited_by, revoked_by, revoked_at, version, created_at, updated_at
                        FROM public.memberships
                        WHERE tenant_id = :tenantId AND id = :membershipId
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("membershipId", membershipId)
                .query(RbacJdbcRepository::mapMembership)
                .optional();
    }

    public Optional<MembershipRecord> lockMembershipByUserAndTenant(UUID tenantId, UUID merchantUserId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, merchant_user_id, system_role, extra_permissions,
                               status, invited_by, revoked_by, revoked_at, version, created_at, updated_at
                        FROM public.memberships
                        WHERE tenant_id = :tenantId AND merchant_user_id = :merchantUserId
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("merchantUserId", merchantUserId)
                .query(RbacJdbcRepository::mapMembership)
                .optional();
    }

    public List<MembershipRecord> listTenantMemberships(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, merchant_user_id, system_role, extra_permissions,
                               status, invited_by, revoked_by, revoked_at, version, created_at, updated_at
                        FROM public.memberships
                        WHERE tenant_id = :tenantId
                        ORDER BY created_at ASC, id ASC
                        """)
                .param("tenantId", tenantId)
                .query(RbacJdbcRepository::mapMembership)
                .list();
    }

    public int countActiveOwners(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer count = jdbcClient
                .sql("""
                        SELECT count(*)
                        FROM public.memberships
                        WHERE tenant_id = :tenantId
                          AND system_role = 'OWNER'
                          AND status = 'ACTIVE'
                        """)
                .param("tenantId", tenantId)
                .query(Integer.class)
                .single();
        return count != null ? count : 0;
    }

    public void insertMembership(
            UUID id,
            UUID tenantId,
            UUID merchantUserId,
            SystemRole role,
            Set<WorkspacePermission> extraPermissions,
            MembershipStatus status,
            UUID invitedBy,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.memberships (
                            id, tenant_id, merchant_user_id, system_role, extra_permissions, status,
                            invited_by, revoked_by, revoked_at, version, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :merchantUserId, :systemRole, :extraPermissions, :status,
                            :invitedBy, NULL, NULL, 1, :now, :now
                        )
                        """)
                .param("id", id)
                .param("tenantId", tenantId)
                .param("merchantUserId", merchantUserId)
                .param("systemRole", role.name())
                .param("extraPermissions", textArrayValue(PermissionPolicy.toCanonicalSortedNames(extraPermissions)))
                .param("status", status.name())
                .param("invitedBy", invitedBy)
                .param("now", utcNow)
                .update();
    }

    public int updateMembershipRoleAndPermissions(
            UUID tenantId,
            UUID membershipId,
            SystemRole role,
            Set<WorkspacePermission> extraPermissions,
            long expectedVersion,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.memberships
                        SET system_role = :systemRole,
                            extra_permissions = :extraPermissions,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :membershipId
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("membershipId", membershipId)
                .param("systemRole", role.name())
                .param("extraPermissions", textArrayValue(PermissionPolicy.toCanonicalSortedNames(extraPermissions)))
                .param("expectedVersion", expectedVersion)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int reactivateMembership(
            UUID tenantId,
            UUID membershipId,
            SystemRole role,
            Set<WorkspacePermission> extraPermissions,
            UUID invitedBy,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.memberships
                        SET system_role = :systemRole,
                            extra_permissions = :extraPermissions,
                            status = 'ACTIVE',
                            invited_by = :invitedBy,
                            revoked_by = NULL,
                            revoked_at = NULL,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :membershipId
                        """)
                .param("tenantId", tenantId)
                .param("membershipId", membershipId)
                .param("systemRole", role.name())
                .param("extraPermissions", textArrayValue(PermissionPolicy.toCanonicalSortedNames(extraPermissions)))
                .param("invitedBy", invitedBy)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int revokeMembership(UUID tenantId, UUID membershipId, UUID revokedBy, long expectedVersion, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        return jdbcClient
                .sql("""
                        UPDATE public.memberships
                        SET status = 'REVOKED',
                            revoked_by = :revokedBy,
                            revoked_at = :now,
                            version = version + 1,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :membershipId
                          AND status = 'ACTIVE'
                          AND version = :expectedVersion
                        """)
                .param("tenantId", tenantId)
                .param("membershipId", membershipId)
                .param("revokedBy", revokedBy)
                .param("expectedVersion", expectedVersion)
                .param("now", utcNow)
                .update();
    }

    public Optional<StaffInvitationRecord> lockPendingInvitationByEmail(UUID tenantId, String normalizedEmail) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, normalized_email, system_role, extra_permissions,
                               invited_by, invited_by_membership_id, accepted_by_membership_id,
                               token_hash, status, expires_at, accepted_at, revoked_at, created_at, updated_at
                        FROM public.staff_invitations
                        WHERE tenant_id = :tenantId
                          AND normalized_email = :email
                          AND status = 'PENDING'
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("email", normalizedEmail)
                .query(RbacJdbcRepository::mapInvitation)
                .optional();
    }

    public Optional<StaffInvitationRecord> lockInvitationById(UUID tenantId, UUID invitationId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, normalized_email, system_role, extra_permissions,
                               invited_by, invited_by_membership_id, accepted_by_membership_id,
                               token_hash, status, expires_at, accepted_at, revoked_at, created_at, updated_at
                        FROM public.staff_invitations
                        WHERE tenant_id = :tenantId AND id = :invitationId
                        FOR UPDATE
                        """)
                .param("tenantId", tenantId)
                .param("invitationId", invitationId)
                .query(RbacJdbcRepository::mapInvitation)
                .optional();
    }

    public List<StaffInvitationRecord> listTenantInvitations(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        SELECT id, tenant_id, normalized_email, system_role, extra_permissions,
                               invited_by, invited_by_membership_id, accepted_by_membership_id,
                               token_hash, status, expires_at, accepted_at, revoked_at, created_at, updated_at
                        FROM public.staff_invitations
                        WHERE tenant_id = :tenantId
                        ORDER BY created_at DESC, id DESC
                        """)
                .param("tenantId", tenantId)
                .query(RbacJdbcRepository::mapInvitation)
                .list();
    }

    public void insertInvitation(
            UUID id,
            UUID tenantId,
            String normalizedEmail,
            SystemRole role,
            Set<WorkspacePermission> extraPermissions,
            UUID invitedBy,
            UUID invitedByMembershipId,
            String tokenHash,
            Instant expiresAt,
            Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        jdbcClient
                .sql("""
                        INSERT INTO public.staff_invitations (
                            id, tenant_id, normalized_email, system_role, extra_permissions,
                            invited_by, invited_by_membership_id, accepted_by_membership_id,
                            token_hash, status, expires_at, accepted_at, revoked_at, created_at, updated_at
                        ) VALUES (
                            :id, :tenantId, :email, :systemRole, :extraPermissions,
                            :invitedBy, :invitedByMembershipId, NULL,
                            :tokenHash, 'PENDING', :expiresAt, NULL, NULL, :now, :now
                        )
                        """)
                .param("id", id)
                .param("tenantId", tenantId)
                .param("email", normalizedEmail)
                .param("systemRole", role.name())
                .param("extraPermissions", textArrayValue(PermissionPolicy.toCanonicalSortedNames(extraPermissions)))
                .param("invitedBy", invitedBy)
                .param("invitedByMembershipId", invitedByMembershipId)
                .param("tokenHash", tokenHash)
                .param("expiresAt", toUtcOffset(expiresAt))
                .param("now", utcNow)
                .update();
    }

    public int markInvitationAccepted(UUID tenantId, UUID invitationId, UUID acceptedByMembershipId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        return jdbcClient
                .sql("""
                        UPDATE public.staff_invitations
                        SET status = 'ACCEPTED',
                            accepted_at = :now,
                            accepted_by_membership_id = :acceptedByMembershipId,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :invitationId
                          AND status = 'PENDING'
                        """)
                .param("tenantId", tenantId)
                .param("invitationId", invitationId)
                .param("acceptedByMembershipId", acceptedByMembershipId)
                .param("now", utcNow)
                .update();
    }

    public int markInvitationRevoked(UUID tenantId, UUID invitationId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        OffsetDateTime utcNow = toUtcOffset(now);
        return jdbcClient
                .sql("""
                        UPDATE public.staff_invitations
                        SET status = 'REVOKED',
                            revoked_at = :now,
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :invitationId
                          AND status = 'PENDING'
                        """)
                .param("tenantId", tenantId)
                .param("invitationId", invitationId)
                .param("now", utcNow)
                .update();
    }

    public int markInvitationExpired(UUID tenantId, UUID invitationId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.staff_invitations
                        SET status = 'EXPIRED',
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND id = :invitationId
                          AND status = 'PENDING'
                        """)
                .param("tenantId", tenantId)
                .param("invitationId", invitationId)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int expireStalePendingInvitationsForTenant(UUID tenantId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        return jdbcClient
                .sql("""
                        UPDATE public.staff_invitations
                        SET status = 'EXPIRED',
                            updated_at = :now
                        WHERE tenant_id = :tenantId
                          AND status = 'PENDING'
                          AND expires_at <= :now
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .update();
    }

    public int countActiveMemberships(UUID tenantId) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer count = jdbcClient
                .sql("""
                        SELECT COUNT(*)
                        FROM public.memberships
                        WHERE tenant_id = :tenantId
                          AND status = 'ACTIVE'
                        """)
                .param("tenantId", tenantId)
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    public int countUnexpiredPendingInvitations(UUID tenantId, Instant now) {
        tenantTxExecutor.bindCurrentTransactionToTenant(tenantId);
        Integer count = jdbcClient
                .sql("""
                        SELECT COUNT(*)
                        FROM public.staff_invitations
                        WHERE tenant_id = :tenantId
                          AND status = 'PENDING'
                          AND expires_at > :now
                        """)
                .param("tenantId", tenantId)
                .param("now", toUtcOffset(now))
                .query(Integer.class)
                .single();
        return count == null ? 0 : count;
    }

    private static MerchantWorkspaceLookupRow mapLookupRow(ResultSet rs, int rowNum) throws SQLException {
        SystemRole role = SystemRole.valueOf(rs.getString("system_role"));
        List<String> extraNames = readTextArray(rs, "extra_permissions");
        Set<WorkspacePermission> extra = PermissionPolicy.parsePersistedExtraPermissions(role, extraNames);
        return new MerchantWorkspaceLookupRow(
                rs.getObject("tenant_id", UUID.class),
                rs.getString("slug"),
                rs.getString("name"),
                role,
                extra,
                MembershipStatus.valueOf(rs.getString("status")));
    }

    private static MembershipRecord mapMembership(ResultSet rs, int rowNum) throws SQLException {
        SystemRole role = SystemRole.valueOf(rs.getString("system_role"));
        List<String> extraNames = readTextArray(rs, "extra_permissions");
        Set<WorkspacePermission> extra = PermissionPolicy.parsePersistedExtraPermissions(role, extraNames);
        return new MembershipRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("merchant_user_id", UUID.class),
                role,
                extra,
                MembershipStatus.valueOf(rs.getString("status")),
                rs.getObject("invited_by", UUID.class),
                rs.getObject("revoked_by", UUID.class),
                toInstant(rs.getObject("revoked_at", OffsetDateTime.class)),
                rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static StaffInvitationRecord mapInvitation(ResultSet rs, int rowNum) throws SQLException {
        SystemRole role = SystemRole.valueOf(rs.getString("system_role"));
        List<String> extraNames = readTextArray(rs, "extra_permissions");
        Set<WorkspacePermission> extra = PermissionPolicy.parsePersistedExtraPermissions(role, extraNames);
        return new StaffInvitationRecord(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getString("normalized_email"),
                role,
                extra,
                rs.getObject("invited_by", UUID.class),
                rs.getObject("invited_by_membership_id", UUID.class),
                rs.getObject("accepted_by_membership_id", UUID.class),
                rs.getString("token_hash"),
                InvitationStatus.valueOf(rs.getString("status")),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant(),
                toInstant(rs.getObject("accepted_at", OffsetDateTime.class)),
                toInstant(rs.getObject("revoked_at", OffsetDateTime.class)),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }

    private static List<String> readTextArray(ResultSet rs, String colName) throws SQLException {
        Array pgArr = rs.getArray(colName);
        if (pgArr == null) {
            return List.of();
        }
        try {
            Object raw = pgArr.getArray();
            if (raw instanceof String[] strArr) {
                return Arrays.asList(strArr);
            }
            if (raw instanceof Object[] objArr) {
                return Arrays.stream(objArr).map(Object::toString).toList();
            }
            return List.of();
        } finally {
            pgArr.free();
        }
    }

    private static AbstractSqlTypeValue textArrayValue(List<String> values) {
        String[] arr = values == null ? new String[0] : values.toArray(String[]::new);
        return new AbstractSqlTypeValue() {
            @Override
            protected Object createTypeValue(Connection con, int sqlType, String typeName) throws SQLException {
                return con.createArrayOf("text", arr);
            }
        };
    }

    private static OffsetDateTime toUtcOffset(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(OffsetDateTime odt) {
        return odt == null ? null : odt.toInstant();
    }
}
