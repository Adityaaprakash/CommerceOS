-- CommerceOS Phase 4A: Immutable Append-Only Stock Movement Ledger (BR-INV-04, BR-INV-06)
-- app_runtime holds strictly SELECT and INSERT; UPDATE and DELETE are revoked.
-- Forward-only migration executed strictly as migration_owner.

CREATE TABLE public.stock_movements (
    id uuid PRIMARY KEY,
    tenant_id uuid NOT NULL REFERENCES public.tenants(id),
    inventory_id uuid NOT NULL,
    type varchar(48) NOT NULL CHECK (type IN (
        'INITIALIZE',
        'RESTOCK',
        'COUNT_CORRECTION',
        'DAMAGE_WRITE_OFF',
        'QUARANTINE_MOVE',
        'RESERVE',
        'RESERVE_RELEASE',
        'RESERVE_EXPIRE',
        'ALLOCATE',
        'ALLOCATE_RELEASE',
        'DISPATCH',
        'RETURN_RESTOCK',
        'RETURN_QUARANTINE'
    )),
    delta_on_hand integer NOT NULL DEFAULT 0,
    delta_reserved integer NOT NULL DEFAULT 0,
    delta_allocated integer NOT NULL DEFAULT 0,
    delta_quarantine integer NOT NULL DEFAULT 0,
    resulting_on_hand integer NOT NULL
        CHECK (resulting_on_hand >= 0),
    resulting_reserved integer NOT NULL
        CHECK (resulting_reserved >= 0),
    resulting_allocated integer NOT NULL
        CHECK (resulting_allocated >= 0),
    resulting_quarantine integer NOT NULL
        CHECK (resulting_quarantine >= 0),
    reference_type varchar(48) NOT NULL,
    reference_id uuid NULL,
    actor_type varchar(32) NOT NULL CHECK (actor_type IN (
        'SYSTEM',
        'MERCHANT_USER',
        'SHOPPER_USER',
        'PLATFORM_USER',
        'WORKER'
    )),
    actor_id varchar(128) NOT NULL,
    operation_key varchar(128) NOT NULL,
    reason varchar(300) NOT NULL,
    occurred_at timestamptz NOT NULL,
    CONSTRAINT uk_stock_movements_tenant_id UNIQUE (tenant_id, id),
    CONSTRAINT uk_stock_movements_tenant_operation_key UNIQUE (tenant_id, operation_key),
    CONSTRAINT fk_stock_movements_tenant_inventory
        FOREIGN KEY (tenant_id, inventory_id) REFERENCES public.inventory_items(tenant_id, id),
    CONSTRAINT chk_stock_movements_resulting_floor CHECK (
        resulting_on_hand::bigint >= resulting_reserved::bigint + resulting_allocated::bigint
    ),
    CONSTRAINT chk_stock_movements_non_zero_or_init CHECK (
        type = 'INITIALIZE'
        OR delta_on_hand <> 0
        OR delta_reserved <> 0
        OR delta_allocated <> 0
        OR delta_quarantine <> 0
    ),
    CONSTRAINT chk_stock_movements_strings_non_blank CHECK (
        length(btrim(reference_type)) BETWEEN 1 AND 48
        AND length(btrim(actor_id)) BETWEEN 1 AND 128
        AND length(btrim(operation_key)) BETWEEN 1 AND 128
        AND length(btrim(reason)) BETWEEN 1 AND 300
    )
);

CREATE INDEX idx_stock_movements_tenant_inv_occ
    ON public.stock_movements (tenant_id, inventory_id, occurred_at DESC, id DESC);

CREATE INDEX idx_stock_movements_tenant_ref
    ON public.stock_movements (tenant_id, reference_type, reference_id)
    WHERE reference_id IS NOT NULL;

ALTER TABLE public.stock_movements ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.stock_movements FORCE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON public.stock_movements
    FOR ALL
    USING (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid)
    WITH CHECK (tenant_id = NULLIF(current_setting('app.tenant_id', true), '')::uuid);

REVOKE ALL ON TABLE public.stock_movements FROM PUBLIC;
GRANT SELECT, INSERT ON TABLE public.stock_movements TO app_runtime;
