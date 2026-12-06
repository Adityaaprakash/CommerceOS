-- COD is opt-in for every tenant; existing stores retain prepaid-only behavior.
ALTER TABLE public.tenant_settings
    ADD COLUMN cod_enabled boolean NOT NULL DEFAULT false;
