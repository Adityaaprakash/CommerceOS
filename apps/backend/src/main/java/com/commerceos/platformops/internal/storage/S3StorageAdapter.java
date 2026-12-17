package com.commerceos.platformops.internal.storage;

import com.commerceos.shared.storage.StorageBucketPurpose;
import com.commerceos.shared.storage.StoragePort;
import com.commerceos.shared.storage.StoragePort.StorageObjectNotFoundException;
import com.commerceos.shared.storage.StoragePort.StorageSizeExceededException;
import com.commerceos.shared.storage.StoragePort.StorageUnavailableException;
import com.commerceos.shared.storage.StoredObjectRef;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.retry.RetryMode;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;

/**
 * Provider-neutral S3-compatible object storage adapter using AWS SDK v2 + bounded URL-connection
 * HTTP transport and AWS SigV4 presigned POST policies enforcing server-side {@code content-length-range},
 * exact key, and declared {@code Content-Type} on quarantine uploads.
 */
@Component
public class S3StorageAdapter implements StoragePort, DisposableBean {

    private static final DateTimeFormatter ISO_EXPIRY =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter SIGV4_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter SIGV4_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final HexFormat HEX = HexFormat.of();

    private final StorageProperties properties;
    private final Clock clock;
    private final Object clientLock = new Object();
    private volatile S3Client s3Client;
    private volatile S3Presigner s3Presigner;

    public S3StorageAdapter(StorageProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public PresignedUrl createPresignedUpload(
            StoredObjectRef objectRef, String contentType, long maxBytes, Duration ttl) {
        Objects.requireNonNull(objectRef, "objectRef must not be null");
        String bucket = resolveBucket(objectRef.bucketPurpose());
        Instant expiresAt = clock.instant().plus(ttl);
        PutObjectRequest putReq = PutObjectRequest.builder()
                .bucket(bucket)
                .key(objectRef.objectKey())
                .contentType(contentType)
                .contentLength(maxBytes)
                .build();
        PutObjectPresignRequest presignReq = PutObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .putObjectRequest(putReq)
                .build();
        String url = presigner().presignPutObject(presignReq).url().toString();
        return new PresignedUrl(url, expiresAt);
    }

    @Override
    public PresignedUploadAuthorization createPresignedPostUpload(
            StoredObjectRef objectRef, String contentType, long maxBytes, Duration ttl, Map<String, String> metadata) {
        Objects.requireNonNull(objectRef, "objectRef must not be null");
        if (objectRef.bucketPurpose() != StorageBucketPurpose.QUARANTINE) {
            throw new IllegalArgumentException("Presigned uploads are restricted to QUARANTINE storage");
        }
        if (contentType == null || contentType.isBlank()) {
            throw new IllegalArgumentException("contentType is required");
        }
        if (maxBytes < 1L) {
            throw new IllegalArgumentException("maxBytes must be positive");
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(ttl);
        String bucket = resolveBucket(objectRef.bucketPurpose());
        String region = requireRegion();
        String accessKey = requireAccessKey();
        String secretKey = requireSecretKey();

        String dateStamp = SIGV4_DATE.format(now);
        String amzDate = SIGV4_TIMESTAMP.format(now);
        String credential = accessKey + "/" + dateStamp + "/" + region + "/s3/aws4_request";

        StringBuilder policyJson = new StringBuilder();
        policyJson
                .append("{\"expiration\":\"")
                .append(ISO_EXPIRY.format(expiresAt))
                .append("\",\"conditions\":[");
        policyJson.append("{\"bucket\":\"").append(escapeJson(bucket)).append("\"},");
        policyJson
                .append("{\"key\":\"")
                .append(escapeJson(objectRef.objectKey()))
                .append("\"},");
        policyJson
                .append("{\"Content-Type\":\"")
                .append(escapeJson(contentType))
                .append("\"},");
        policyJson.append("[\"content-length-range\",1,").append(maxBytes).append("],");
        policyJson.append("{\"x-amz-algorithm\":\"AWS4-HMAC-SHA256\"},");
        policyJson
                .append("{\"x-amz-credential\":\"")
                .append(escapeJson(credential))
                .append("\"},");
        policyJson.append("{\"x-amz-date\":\"").append(amzDate).append("\"}");

        Map<String, String> formFields = new LinkedHashMap<>();
        formFields.put("key", objectRef.objectKey());
        formFields.put("Content-Type", contentType);
        formFields.put("x-amz-algorithm", "AWS4-HMAC-SHA256");
        formFields.put("x-amz-credential", credential);
        formFields.put("x-amz-date", amzDate);

        if (metadata != null) {
            metadata.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
                String headerName = "x-amz-meta-" + entry.getKey().toLowerCase(java.util.Locale.ROOT);
                policyJson
                        .append(",{\"")
                        .append(escapeJson(headerName))
                        .append("\":\"")
                        .append(escapeJson(entry.getValue()))
                        .append("\"}");
                formFields.put(headerName, entry.getValue());
            });
        }
        policyJson.append("]}");

        String policyBase64 =
                Base64.getEncoder().encodeToString(policyJson.toString().getBytes(StandardCharsets.UTF_8));
        byte[] signingKey = deriveSigningKey(secretKey, dateStamp, region, "s3");
        String signature = HEX.formatHex(hmacSha256(signingKey, policyBase64.getBytes(StandardCharsets.UTF_8)));

        formFields.put("Policy", policyBase64);
        formFields.put("X-Amz-Signature", signature);

        String postUrl = resolvePostTargetUrl(bucket, region);
        return new PresignedUploadAuthorization("POST", postUrl, Map.copyOf(formFields), Map.of(), maxBytes, expiresAt);
    }

    @Override
    public PresignedUrl createPresignedDownload(StoredObjectRef objectRef, Duration ttl) {
        return createPresignedDownload(objectRef, ttl, null, null);
    }

    @Override
    public PresignedUrl createPresignedDownload(
            StoredObjectRef objectRef, Duration ttl, String responseContentType, String responseContentDisposition) {
        Objects.requireNonNull(objectRef, "objectRef must not be null");
        String bucket = resolveBucket(objectRef.bucketPurpose());
        Instant expiresAt = clock.instant().plus(ttl);
        GetObjectRequest.Builder getBuilder =
                GetObjectRequest.builder().bucket(bucket).key(objectRef.objectKey());
        if (responseContentType != null && !responseContentType.isBlank()) {
            getBuilder.responseContentType(responseContentType);
        }
        if (responseContentDisposition != null && !responseContentDisposition.isBlank()) {
            getBuilder.responseContentDisposition(responseContentDisposition);
        }
        GetObjectPresignRequest presignReq = GetObjectPresignRequest.builder()
                .signatureDuration(ttl)
                .getObjectRequest(getBuilder.build())
                .build();
        String url = presigner().presignGetObject(presignReq).url().toString();
        return new PresignedUrl(url, expiresAt);
    }

    @Override
    public Optional<StorageObjectMetadata> headObject(StoredObjectRef objectRef) {
        Objects.requireNonNull(objectRef, "objectRef must not be null");
        String bucket = resolveBucket(objectRef.bucketPurpose());
        try {
            HeadObjectResponse head = client().headObject(HeadObjectRequest.builder()
                    .bucket(bucket)
                    .key(objectRef.objectKey())
                    .build());
            return Optional.of(new StorageObjectMetadata(
                    objectRef,
                    head.contentLength(),
                    head.contentType(),
                    head.eTag(),
                    head.metadata() == null ? Map.of() : Map.copyOf(head.metadata())));
        } catch (NoSuchKeyException ex) {
            return Optional.empty();
        } catch (RuntimeException ex) {
            throw new StorageUnavailableException("Object storage headObject failed", ex);
        }
    }

    @Override
    public byte[] readBoundedBytes(StoredObjectRef objectRef, long maxBytes) {
        Objects.requireNonNull(objectRef, "objectRef must not be null");
        if (maxBytes < 1L || maxBytes > 64L * 1024L * 1024L) {
            throw new IllegalArgumentException("maxBytes out of supported bounds");
        }
        String bucket = resolveBucket(objectRef.bucketPurpose());
        try (InputStream in = client().getObject(GetObjectRequest.builder()
                .bucket(bucket)
                .key(objectRef.objectKey())
                .build())) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(maxBytes, 65_536L));
            byte[] buf = new byte[8192];
            long total = 0L;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new StorageSizeExceededException(
                            "Object exceeded bounded read ceiling of " + maxBytes + " bytes.");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (NoSuchKeyException ex) {
            throw new StorageObjectNotFoundException("Storage object not found: " + objectRef.objectKey());
        } catch (StorageSizeExceededException ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw new StorageUnavailableException("Failed reading bounded object stream from storage", ex);
        }
    }

    @Override
    public void putTrustedBytes(StoredObjectRef objectRef, String contentType, byte[] bytes) {
        Objects.requireNonNull(objectRef, "objectRef must not be null");
        Objects.requireNonNull(bytes, "bytes must not be null");
        String bucket = resolveBucket(objectRef.bucketPurpose());
        try {
            client().putObject(
                            PutObjectRequest.builder()
                                    .bucket(bucket)
                                    .key(objectRef.objectKey())
                                    .contentType(contentType)
                                    .contentLength((long) bytes.length)
                                    .build(),
                            RequestBody.fromBytes(bytes));
        } catch (RuntimeException ex) {
            throw new StorageUnavailableException("Object storage putObject failed", ex);
        }
    }

    @Override
    public void copyObject(StoredObjectRef source, StoredObjectRef destination) {
        Objects.requireNonNull(source, "source must not be null");
        Objects.requireNonNull(destination, "destination must not be null");
        String srcBucket = resolveBucket(source.bucketPurpose());
        String dstBucket = resolveBucket(destination.bucketPurpose());
        try {
            client().copyObject(CopyObjectRequest.builder()
                    .sourceBucket(srcBucket)
                    .sourceKey(source.objectKey())
                    .destinationBucket(dstBucket)
                    .destinationKey(destination.objectKey())
                    .build());
        } catch (NoSuchKeyException ex) {
            throw new StorageObjectNotFoundException("Source quarantine object not found: " + source.objectKey());
        } catch (RuntimeException ex) {
            throw new StorageUnavailableException("Object storage copyObject failed", ex);
        }
    }

    @Override
    public void deleteObject(StoredObjectRef objectRef) {
        Objects.requireNonNull(objectRef, "objectRef must not be null");
        String bucket = resolveBucket(objectRef.bucketPurpose());
        try {
            client().deleteObject(DeleteObjectRequest.builder()
                    .bucket(bucket)
                    .key(objectRef.objectKey())
                    .build());
        } catch (RuntimeException ex) {
            throw new StorageUnavailableException("Object storage deleteObject failed", ex);
        }
    }

    @Override
    public void destroy() {
        synchronized (clientLock) {
            if (s3Client != null) {
                s3Client.close();
            }
            if (s3Presigner != null) {
                s3Presigner.close();
            }
        }
    }

    private S3Client client() {
        S3Client existing = this.s3Client;
        if (existing != null) {
            return existing;
        }
        synchronized (clientLock) {
            if (this.s3Client == null) {
                var builder = S3Client.builder()
                        .region(Region.of(requireRegion()))
                        .credentialsProvider(StaticCredentialsProvider.create(
                                AwsBasicCredentials.create(requireAccessKey(), requireSecretKey())))
                        .httpClientBuilder(UrlConnectionHttpClient.builder()
                                .connectionTimeout(Duration.ofSeconds(5))
                                .socketTimeout(Duration.ofSeconds(15)))
                        .overrideConfiguration(ClientOverrideConfiguration.builder()
                                .retryStrategy(RetryMode.STANDARD)
                                .apiCallAttemptTimeout(Duration.ofSeconds(15))
                                .apiCallTimeout(Duration.ofSeconds(30))
                                .build())
                        .serviceConfiguration(S3Configuration.builder()
                                .pathStyleAccessEnabled(properties.resolvedPathStyleAccess())
                                .build());
                if (properties.endpoint() != null && !properties.endpoint().isBlank()) {
                    builder.endpointOverride(URI.create(properties.endpoint().trim()));
                }
                this.s3Client = builder.build();
            }
            return this.s3Client;
        }
    }

    private S3Presigner presigner() {
        S3Presigner existing = this.s3Presigner;
        if (existing != null) {
            return existing;
        }
        synchronized (clientLock) {
            if (this.s3Presigner == null) {
                var builder = S3Presigner.builder()
                        .region(Region.of(requireRegion()))
                        .credentialsProvider(StaticCredentialsProvider.create(
                                AwsBasicCredentials.create(requireAccessKey(), requireSecretKey())))
                        .serviceConfiguration(S3Configuration.builder()
                                .pathStyleAccessEnabled(properties.resolvedPathStyleAccess())
                                .build());
                if (properties.endpoint() != null && !properties.endpoint().isBlank()) {
                    builder.endpointOverride(URI.create(properties.endpoint().trim()));
                }
                this.s3Presigner = builder.build();
            }
            return this.s3Presigner;
        }
    }

    private String resolvePostTargetUrl(String bucket, String region) {
        if (properties.endpoint() != null && !properties.endpoint().isBlank()) {
            String base = properties.endpoint().trim().replaceAll("/+$", "");
            if (properties.resolvedPathStyleAccess()) {
                return base + "/" + bucket;
            }
            URI uri = URI.create(base);
            String portPart = uri.getPort() > 0 ? ":" + uri.getPort() : "";
            return uri.getScheme() + "://" + bucket + "." + uri.getHost() + portPart;
        }
        return "https://" + bucket + ".s3." + region + ".amazonaws.com";
    }

    private String resolveBucket(StorageBucketPurpose purpose) {
        String raw = switch (purpose) {
            case QUARANTINE -> properties.quarantineBucket();
            case MEDIA -> properties.mediaBucket();
            case INVOICES -> firstNonBlank(properties.documentsBucket(), properties.quarantineBucket());
            case EXPORTS ->
                firstNonBlank(properties.exportsBucket(), properties.documentsBucket(), properties.quarantineBucket());
        };
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("Storage bucket not configured for " + purpose);
        }
        return raw.trim();
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return null;
    }

    private String requireRegion() {
        if (properties.region() == null || properties.region().isBlank()) {
            throw new IllegalStateException("commerceos.storage.region is required");
        }
        return properties.region().trim();
    }

    private String requireAccessKey() {
        if (properties.accessKey() == null || properties.accessKey().isBlank()) {
            throw new IllegalStateException("commerceos.storage.access-key is required");
        }
        return properties.accessKey().trim();
    }

    private String requireSecretKey() {
        if (properties.secretKey() == null || properties.secretKey().isBlank()) {
            throw new IllegalStateException("commerceos.storage.secret-key is required");
        }
        return properties.secretKey().trim();
    }

    private static byte[] deriveSigningKey(String secretKey, String dateStamp, String region, String service) {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, dateStamp.getBytes(StandardCharsets.UTF_8));
        byte[] kRegion = hmacSha256(kDate, region.getBytes(StandardCharsets.UTF_8));
        byte[] kService = hmacSha256(kRegion, service.getBytes(StandardCharsets.UTF_8));
        return hmacSha256(kService, "aws4_request".getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("HMAC-SHA256 signing error", ex);
        }
    }

    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
