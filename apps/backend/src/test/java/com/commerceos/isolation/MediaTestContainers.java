package com.commerceos.isolation;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;

/**
 * Shared JVM-scoped singleton S3 ({@code pgsty/silo}) and ClamAV ({@code clamav/clamav})
 * Testcontainers harness so multiple integration test suites verify against real providers
 * without exceeding CI or local Docker memory limits.
 */
public final class MediaTestContainers {

    public static final String ACCESS_KEY = "commerceos_test_s3";
    public static final String SECRET_KEY = IsolationTestSupport.randomSecretBase64();
    public static final String QUARANTINE_BUCKET = "commerceos-quarantine";
    public static final String MEDIA_BUCKET = "commerceos-media";

    private static volatile MediaTestContainers instance;
    private static final Object LOCK = new Object();

    private final GenericContainer<?> s3Container;
    private final GenericContainer<?> clamAvContainer;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private MediaTestContainers() {
        this.s3Container = IsolationTestSupport.createS3Container(ACCESS_KEY, SECRET_KEY);
        this.clamAvContainer = IsolationTestSupport.createClamAvContainer();
        this.s3Container.start();
        this.clamAvContainer.start();
        IsolationTestSupport.ensurePrivateBucketsExist(
                s3Endpoint(), ACCESS_KEY, SECRET_KEY, QUARANTINE_BUCKET, MEDIA_BUCKET);
    }

    public static MediaTestContainers getOrStart() {
        MediaTestContainers existing = instance;
        if (existing != null) {
            return existing;
        }
        synchronized (LOCK) {
            if (instance == null) {
                instance = new MediaTestContainers();
            }
            return instance;
        }
    }

    public String s3Endpoint() {
        return "http://" + s3Container.getHost() + ":" + s3Container.getMappedPort(9000);
    }

    public String clamAvHost() {
        return clamAvContainer.getHost();
    }

    public int clamAvPort() {
        return clamAvContainer.getMappedPort(3310);
    }

    public void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("commerceos.storage.endpoint", this::s3Endpoint);
        registry.add("commerceos.storage.region", () -> "ap-south-1");
        registry.add("commerceos.storage.access-key", () -> ACCESS_KEY);
        registry.add("commerceos.storage.secret-key", () -> SECRET_KEY);
        registry.add("commerceos.storage.quarantine-bucket", () -> QUARANTINE_BUCKET);
        registry.add("commerceos.storage.media-bucket", () -> MEDIA_BUCKET);
        registry.add("commerceos.storage.path-style-access", () -> "true");
        registry.add("commerceos.clamav.host", this::clamAvHost);
        registry.add("commerceos.clamav.port", this::clamAvPort);
        registry.add("commerceos.clamav.connect-timeout-ms", () -> "3000");
        registry.add("commerceos.clamav.read-timeout-ms", () -> "15000");
        registry.add("commerceos.clamav.chunk-size-bytes", () -> "8192");
    }

    public void clearBuckets() {
        IsolationTestSupport.clearS3Bucket(s3Endpoint(), ACCESS_KEY, SECRET_KEY, QUARANTINE_BUCKET);
        IsolationTestSupport.clearS3Bucket(s3Endpoint(), ACCESS_KEY, SECRET_KEY, MEDIA_BUCKET);
    }

    public HttpResponse<String> executePresignedPost(
            String url, Map<String, String> formFields, String fileContentType, String fileName, byte[] fileBytes)
            throws IOException, InterruptedException {
        String boundary = "----CommerceOsBoundary" + Long.toHexString(System.nanoTime());
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Map.Entry<String, String> entry : formFields.entrySet()) {
            writeFieldPart(body, boundary, entry.getKey(), entry.getValue());
        }
        writeFilePart(body, boundary, "file", fileName, fileContentType, fileBytes);
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public HttpResponse<String> anonymousGetObject(String bucket, String key) throws IOException, InterruptedException {
        String target = s3Endpoint() + "/" + bucket + "/" + key;
        HttpRequest request = HttpRequest.newBuilder(URI.create(target))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void writeFieldPart(ByteArrayOutputStream body, String boundary, String name, String value)
            throws IOException {
        String part = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
        body.write(part.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeFilePart(
            ByteArrayOutputStream body,
            String boundary,
            String fieldName,
            String fileName,
            String contentType,
            byte[] data)
            throws IOException {
        String header = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + fieldName + "\"; filename=\"" + fileName + "\"\r\n"
                + "Content-Type: " + contentType + "\r\n\r\n";
        body.write(header.getBytes(StandardCharsets.UTF_8));
        body.write(data);
        body.write("\r\n".getBytes(StandardCharsets.UTF_8));
    }
}
