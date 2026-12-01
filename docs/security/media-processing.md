# CommerceOS Media Processing & Malware Scanning Runbook

## 1. Security Architecture & Trust Boundaries

CommerceOS separates untrusted merchant uploads from safe storefront delivery using a strict, fail-closed quarantine-to-derivative pipeline (`ADR-013`):

1. **Private-by-Default Storage (`StoragePort` / `S3StorageAdapter`)**:
   - `commerceos-quarantine` and `commerceos-media` buckets are strictly private (`anonymous none`).
   - Merchants receive short-lived (`10` minutes) AWS SigV4 **presigned POST policies** bound to a single tenant-prefixed key (`quarantine/{tenantId}/{mediaId}/{uploadId}`), exact declared `Content-Type` (`image/jpeg` or `image/png`), and server-enforced `content-length-range` (`1 .. expectedSizeBytes <= 10 MiB`).
   - Browser/client upload helpers (`@commerceos/api-client`) submit `multipart/form-data` directly to S3 with `credentials: "omit"` and never attach CommerceOS session cookies, `Authorization`, or `X-CSRF-Token`.

2. **Immutable Staging Snapshot (`completeUpload`)**:
   - Upon `POST /api/v1/merchant/media/uploads/{mediaId}/complete` (with strong `If-Match`), `MediaService` inspects metadata (`HEAD`), copies `quarantine/{t}/{m}/{u}` into a backend-only `staging/{t}/{m}/{attemptToken}` key, reads and hashes the staged copy (`source_checksum`), and removes the mutable `quarantine` key.
   - Only after staging succeeds does TX#2 transition `UPLOADING -> QUARANTINED` and enqueue a transactional `MEDIA_SCAN_REQUESTED` tenant outbox event.
   - If the database commit fails or concurrent `completeUpload` loses optimistic lock `If-Match`, the unique `staging` object is deleted immediately.

3. **Malware Scanning (`ClamAvMalwareScanner` / `clamd` TCP `INSTREAM`)**:
   - In Compose (`compose.yaml`), `clamav` (`clamav/clamav:1.5.5-debian13-slim`) runs on the internal `commerceos_net` network only (`media-scan` profile).
   - `MediaProcessingOutboxHandler` streams the exact staged bytes (`<= 10 MiB` hard frame cap, connect `3s`, read `15s`) over `INSTREAM` to `clamd`:
     - `CLEAN`: proceeds to binary & pixel sanitization.
     - `INFECTED` / `SIZE_LIMIT_EXCEEDED`: terminally marks `product_images` as `REJECTED` (`active = false`, `object_key = NULL`), deletes `staged_key`/`quarantine_key`, records `MEDIA_REJECTED` audit, and completes the outbox message without retrying.
     - `UNAVAILABLE` / `TIMEOUT` / `INVALID_RESPONSE`: clears `processing_attempt_id`/`processing_lease_until` back to `QUARANTINED` and throws a non-terminal `OutboxHandlingException` so `OutboxCoordinator` retries with backoff (and dead-letters after `max_attempts` without ever publishing).

4. **Structural Validation & EXIF-Stripping Re-Encode (`SafeImageProcessor`)**:
   - Powered by **TwelveMonkeys ImageIO** (`imageio-jpeg`, `imageio-metadata`) with `ImageIO.setUseCache(false)` and a concurrency semaphore (`4` concurrent transforms per instance).
   - Rejects `MZ` executables, `PK\x03\x04` archives, SVG/XML/HTML/script prefixes (`<svg`, `<?xml`, `<!doctype`, `<html`, `<script`, `%PDF-`), trailing polyglot data after JPEG `EOI` (`FF D9`) or PNG `IEND`, animated PNG (`acTL`/`fcTL`) / multi-frame images, and oversized image headers (`> 4096x4096` or `> 16,777,216` pixels) **before** allocating full raster buffers.
   - Normalizes EXIF Orientation (`1..8`) into pixel orientation, paints onto a fresh in-memory RGB/ARGB `BufferedImage` canvas (dropping every APP/EXIF/XMP/COM/tEXt/iTXt/zTXt metadata segment), and re-encodes a clean JPEG/PNG derivative.

5. **Fenced Finalization & Publication Readiness**:
   - Derivatives are written to `media/{tenantId}/{productId}/{mediaId}/{derivativeId}.{ext}` in the private `MEDIA` bucket before TX finalization.
   - Workers fence every DB transition on `(tenant_id, id, status = 'SCANNING', processing_attempt_id = attemptId)`. Stale workers returning late after lease expiry are rejected (`finalizePublishedDerivative` returns `false`) and immediately delete their unreferenced derivative object.
   - Database constraints (`V016__catalog_product_images.sql`) guarantee non-`PUBLISHED` rows always keep `object_key IS NULL`, and `RealProductPublicationReadiness` blocks product publication until at least one `PUBLISHED`, `active = true`, non-blank `alt_text` image exists.

## 2. Production Configuration & Fail-Closed Startup Checks

`StorageStartupValidator` fails closed at startup in `prod` if any of the following are missing or insecure:

- `COMMERCEOS_S3_REGION`, `COMMERCEOS_S3_BUCKET_QUARANTINE`, `COMMERCEOS_S3_BUCKET_MEDIA` (`quarantine` and `media` buckets must be distinct)
- `COMMERCEOS_S3_ACCESS_KEY`, `COMMERCEOS_S3_SECRET_KEY`
- `commerceos.storage.endpoint` (when specified for S3-compatible providers, must use `https://`)
- `COMMERCEOS_CLAMAV_HOST` and valid TCP port (`1..65535`)

## 3. Local Operations & Verification Commands

- **Start base Compose services plus ClamAV**:
  ```powershell
  docker compose --profile media-scan up -d --wait
  ```
- **Verify ClamAV daemon and signature database freshness**:
  ```powershell
  docker exec commerceos-clamav /usr/local/bin/clamdcheck.sh
  docker exec commerceos-clamav clamdscan --version
  ```
- **Inspect stuck or dead-lettered media outbox jobs (as operator/migration role)**:
  Look for `event_type = 'MEDIA_SCAN_REQUESTED'` in `public.outbox_events` (`state IN ('FAILED', 'DEAD_LETTER')`) alongside `public.product_images` rows in `'QUARANTINED'` or `'REJECTED'`. Transient ClamAV outages leave rows cleanly in `QUARANTINED` (never `PUBLISHED`) and recover automatically once `clamd` is healthy.
