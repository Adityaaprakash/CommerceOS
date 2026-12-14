-- Server-generated upload identity and quarantine metadata for private return evidence.

ALTER TABLE public.return_evidence
    ADD COLUMN upload_id uuid NULL,
    ADD COLUMN quarantine_key varchar(255) NULL,
    ADD COLUMN expected_content_type varchar(128) NULL,
    ADD COLUMN expected_size_bytes bigint NULL CHECK (expected_size_bytes > 0),
    ADD COLUMN verified_size_bytes bigint NULL CHECK (verified_size_bytes > 0),
    ADD COLUMN verified_content_type varchar(128) NULL;

CREATE UNIQUE INDEX uk_return_evidence_upload_id
    ON public.return_evidence (tenant_id, upload_id)
    WHERE upload_id IS NOT NULL;
