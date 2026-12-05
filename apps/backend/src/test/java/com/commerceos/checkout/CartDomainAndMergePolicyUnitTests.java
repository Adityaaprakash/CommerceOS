package com.commerceos.checkout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.commerceos.catalog.domain.AddonInputPolicy;
import com.commerceos.catalog.domain.AddonInputPolicy.CanonicalSelectionEntry;
import com.commerceos.catalog.domain.AddonType;
import com.commerceos.checkout.domain.Cart;
import com.commerceos.checkout.domain.CartInputPolicy;
import com.commerceos.checkout.domain.CartMergePolicy;
import com.commerceos.checkout.domain.CartMergePolicy.ComponentDemandUnit;
import com.commerceos.checkout.domain.CartMergePolicy.MergeAllocationResult;
import com.commerceos.checkout.domain.CartMergePolicy.MergeCandidate;
import com.commerceos.checkout.domain.CartStatus;
import com.commerceos.checkout.domain.CartStoredSelection;
import com.commerceos.shared.error.CommerceOsException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CartDomainAndMergePolicyUnitTests {

    private static final UUID TENANT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID PROD_A = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID VAR_A = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID PROD_B = UUID.fromString("44444444-4444-4444-4444-444444444444");
    private static final UUID VAR_B = UUID.fromString("55555555-5555-5555-5555-555555555555");
    private static final UUID PATCH_VAR = UUID.fromString("66666666-6666-6666-6666-666666666666");
    private static final UUID ADDON_NAME = UUID.fromString("77777777-7777-7777-7777-777777777771");
    private static final UUID ADDON_NUM = UUID.fromString("77777777-7777-7777-7777-777777777772");
    private static final Instant NOW = Instant.parse("2026-12-04T06:00:00Z");

    @Test
    void exclusiveOwnerAndGuestTokenSecurityInvariants() {
        UUID custId = UUID.randomUUID();
        String guestHash = "a".repeat(64);
        Instant exp = NOW.plusSeconds(3600);

        Cart accountCart = new Cart(
                UUID.randomUUID(),
                TENANT_ID,
                custId,
                null,
                CartStatus.ACTIVE,
                null,
                null,
                null,
                null,
                exp,
                1L,
                NOW,
                NOW);
        Cart guestCart = new Cart(
                UUID.randomUUID(),
                TENANT_ID,
                null,
                guestHash,
                CartStatus.ACTIVE,
                null,
                null,
                null,
                null,
                exp,
                1L,
                NOW,
                NOW);
        Cart anonymized = new Cart(
                UUID.randomUUID(), TENANT_ID, null, null, CartStatus.EXPIRED, null, null, null, NOW, exp, 2L, NOW, NOW);

        assertThat(accountCart.isGuest()).isFalse();
        assertThat(guestCart.isGuest()).isTrue();
        assertThat(anonymized.isExpiredAt(exp)).isTrue();

        assertThatThrownBy(() -> new Cart(
                        UUID.randomUUID(),
                        TENANT_ID,
                        custId,
                        guestHash,
                        CartStatus.ACTIVE,
                        null,
                        null,
                        null,
                        null,
                        exp,
                        1L,
                        NOW,
                        NOW))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Cart(
                        UUID.randomUUID(),
                        TENANT_ID,
                        null,
                        null,
                        CartStatus.ACTIVE,
                        null,
                        null,
                        null,
                        null,
                        exp,
                        1L,
                        NOW,
                        NOW))
                .isInstanceOf(IllegalArgumentException.class);

        String tok1 = CartInputPolicy.generateOpaqueGuestToken();
        String tok2 = CartInputPolicy.generateOpaqueGuestToken();
        assertThat(tok1).isNotEqualTo(tok2);
        assertThat(CartInputPolicy.isPlausibleGuestToken(tok1)).isTrue();
        assertThat(CartInputPolicy.isPlausibleGuestToken("short")).isFalse();
        assertThat(CartInputPolicy.isPlausibleGuestToken("bad token with spaces!"))
                .isFalse();
    }

    @Test
    void canonicalConfigurationHashOrderIndependenceAndNumberZeroPreservation() {
        String h1 = AddonInputPolicy.computeConfigurationHash(List.of(
                new CanonicalSelectionEntry(ADDON_NAME, AddonType.TEXT, "MESSI", null),
                new CanonicalSelectionEntry(ADDON_NUM, AddonType.NUMBER, "07", null)));
        String h2 = AddonInputPolicy.computeConfigurationHash(List.of(
                new CanonicalSelectionEntry(ADDON_NUM, AddonType.NUMBER, "07", null),
                new CanonicalSelectionEntry(ADDON_NAME, AddonType.TEXT, "MESSI", null)));
        String hSingleDigitSeven = AddonInputPolicy.computeConfigurationHash(List.of(
                new CanonicalSelectionEntry(ADDON_NAME, AddonType.TEXT, "MESSI", null),
                new CanonicalSelectionEntry(ADDON_NUM, AddonType.NUMBER, "7", null)));

        assertThat(h1).isEqualTo(h2).hasSize(64);
        assertThat(h1).isNotEqualTo(hSingleDigitSeven);
    }

    @Test
    void checkedQuantityBoundsRejectOverflowAndOutOfRangeValues() {
        assertThat(CartInputPolicy.validateQuantity(1, "/quantity", 10)).isEqualTo(1);
        assertThat(CartInputPolicy.validateQuantity(10, "/quantity", 10)).isEqualTo(10);
        assertThatThrownBy(() -> CartInputPolicy.validateQuantity(0, "/quantity", 10))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> CartInputPolicy.validateQuantity(11, "/quantity", 10))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> CartInputPolicy.checkedAddQuantity(6, 5, "/quantity", 10))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> CartInputPolicy.checkedAddQuantity(Integer.MAX_VALUE, 1, "/quantity", 10))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> CartInputPolicy.validateCartBounds(26, 26, 25, 50))
                .isInstanceOf(CommerceOsException.class);
        assertThatThrownBy(() -> CartInputPolicy.validateCartBounds(5, 51, 25, 50))
                .isInstanceOf(CommerceOsException.class);
    }

    @Test
    void mergeCapsBaseStockAndSharedComponentStockDeterministically() {
        List<CartStoredSelection> patchCfg = List.of(new CartStoredSelection(
                ADDON_NAME, "ucl_patch", AddonType.OPTION_COMPONENT, "UCL Patch", "SELECTED", PATCH_VAR));

        MergeCandidate accountLineA = new MergeCandidate(
                "l-acc-a",
                PROD_A,
                VAR_A,
                "a".repeat(64),
                patchCfg,
                true,
                null,
                "Home Jersey",
                true,
                2,
                3,
                List.of(new ComponentDemandUnit(PATCH_VAR, 1)));
        MergeCandidate guestLineB = new MergeCandidate(
                "l-guest-b",
                PROD_B,
                VAR_B,
                "b".repeat(64),
                patchCfg,
                true,
                null,
                "Away Jersey",
                false,
                0,
                3,
                List.of(new ComponentDemandUnit(PATCH_VAR, 1)));
        MergeCandidate invalidLine = new MergeCandidate(
                "l-bad",
                PROD_B,
                VAR_B,
                "c".repeat(64),
                List.of(),
                false,
                "PRODUCT_UNAVAILABLE",
                "Archived Scarf",
                false,
                0,
                2,
                List.of());

        MergeAllocationResult res = CartMergePolicy.allocateMerge(
                List.of(accountLineA, guestLineB, invalidLine), Map.of(VAR_A, 10, VAR_B, 10, PATCH_VAR, 4), 10, 25, 50);

        // Account line gets all 4 patches (requested 5 -> retained 4, COMPONENT_STOCK_UNAVAILABLE);
        // Guest line B gets 0 remaining patches -> dropped with warning; invalidLine -> PRODUCT_UNAVAILABLE.
        assertThat(res.retainedLines()).hasSize(1);
        assertThat(res.retainedLines().getFirst().variantId()).isEqualTo(VAR_A);
        assertThat(res.retainedLines().getFirst().quantity()).isEqualTo(4);
        assertThat(res.warnings()).hasSize(3);
        assertThat(res.warnings().get(0).reasonCode()).isEqualTo("COMPONENT_STOCK_UNAVAILABLE");
        assertThat(res.warnings().get(0).requestedQuantity()).isEqualTo(5);
        assertThat(res.warnings().get(0).retainedQuantity()).isEqualTo(4);
        assertThat(res.warnings().get(1).reasonCode()).isEqualTo("COMPONENT_STOCK_UNAVAILABLE");
        assertThat(res.warnings().get(1).retainedQuantity()).isZero();
        assertThat(res.warnings().get(2).reasonCode()).isEqualTo("PRODUCT_UNAVAILABLE");
    }

    @Test
    void mergeHandlesSameSkuAsBaseAndComponentAndLineLimits() {
        List<CartStoredSelection> selfComp = List.of(new CartStoredSelection(
                ADDON_NAME, "extra_kit", AddonType.OPTION_COMPONENT, "Extra Kit", "SELECTED", VAR_A));

        // Each unit needs 1 base + 1 component of VAR_A = 2 units per item; available = 5 -> max retained = 2!
        MergeCandidate selfRefLine = new MergeCandidate(
                "l-self",
                PROD_A,
                VAR_A,
                "d".repeat(64),
                selfComp,
                true,
                null,
                "Kit Bundle",
                true,
                2,
                2,
                List.of(new ComponentDemandUnit(VAR_A, 1)));

        MergeAllocationResult res = CartMergePolicy.allocateMerge(List.of(selfRefLine), Map.of(VAR_A, 5), 10, 25, 50);

        assertThat(res.retainedLines()).hasSize(1);
        assertThat(res.retainedLines().getFirst().quantity()).isEqualTo(2);
        assertThat(res.warnings()).hasSize(1);
        assertThat(res.warnings().getFirst().reasonCode()).isEqualTo("INSUFFICIENT_STOCK");
    }

    @Test
    void mergeEnforcesMaxLineAndMaxUnitCapsWithDistinctReasonCodes() {
        MergeCandidate line1 = new MergeCandidate(
                "l1", PROD_A, VAR_A, "a".repeat(64), List.of(), true, null, "Item A", true, 4, 0, List.of());
        MergeCandidate line2 = new MergeCandidate(
                "l2", PROD_B, VAR_B, "b".repeat(64), List.of(), true, null, "Item B", false, 0, 5, List.of());
        MergeCandidate line3 = new MergeCandidate(
                "l3", PROD_B, PATCH_VAR, "c".repeat(64), List.of(), true, null, "Item C", false, 0, 3, List.of());

        MergeAllocationResult res = CartMergePolicy.allocateMerge(
                List.of(line1, line2, line3), Map.of(VAR_A, 20, VAR_B, 20, PATCH_VAR, 20), 10, 2, 6);

        // maxUnits=6 allows line1=4 and caps line2=2 (CART_UNIT_LIMIT_REACHED), then maxLines=2 drops line3
        // (CART_LINE_LIMIT_REACHED).
        assertThat(res.retainedLines()).hasSize(2);
        assertThat(res.retainedLines().get(0).quantity()).isEqualTo(4);
        assertThat(res.retainedLines().get(1).quantity()).isEqualTo(2);
        assertThat(res.warnings()).hasSize(2);
        assertThat(res.warnings().get(0).reasonCode()).isEqualTo("CART_UNIT_LIMIT_REACHED");
        assertThat(res.warnings().get(1).reasonCode()).isEqualTo("CART_LINE_LIMIT_REACHED");
    }
}
