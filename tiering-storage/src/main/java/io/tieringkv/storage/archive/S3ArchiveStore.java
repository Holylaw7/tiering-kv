package io.tieringkv.storage.archive;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * 纯 JDK 21 {@link HttpClient} + AWS SigV4 零新依赖 S3 归档后端（Wave 4 K3-3，ADR-0378）：
 * <ul>
 *   <li>兼容 RustFS / MinIO（默认 Path-Style）与 AWS S3（支持 Virtual-Host Style）；</li>
 *   <li>大对象（{@code .sst} / {@code checkpoint.bin} / 大 WAL 段）严格走流式上传（{@code BodyPublishers.ofFile}
 *       或固定长度流式切片），复用已算 SHA-256 填 {@code x-amz-content-sha256}，杜绝整文件入堆 OOM；</li>
 *   <li>Put-Once 不可变语义：{@code HEAD} 预检 + {@code PUT}（兼容 {@code 412}/{@code 409} 复查），
 *       同内容幂等返回，异内容抛 {@link ArchiveConflictException}；</li>
 *   <li>内置超时与 {@code 429/5xx} 指数退避重试；{@code accessKey/secretKey} 严禁进入日志、异常或位置描述。</li>
 * </ul>
 */
public final class S3ArchiveStore implements ArchiveStore {

    private static final Logger log = LoggerFactory.getLogger(S3ArchiveStore.class);

    public static final String HEADER_CONTENT_SHA256 = "x-amz-content-sha256";
    public static final String HEADER_DATE = "x-amz-date";
    public static final String HEADER_META_SHA256 = "x-amz-meta-tkv-sha256";
    public static final String EMPTY_PAYLOAD_SHA256 =
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private static final int SMALL_BUFFER_THRESHOLD_BYTES = 256 * 1024;
    private static final int STREAM_VERIFY_BUFFER_BYTES = 64 * 1024;
    private static final DateTimeFormatter AMZ_DATE_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd", Locale.ROOT).withZone(ZoneOffset.UTC);

    public record Config(
            String endpoint,
            String region,
            String bucket,
            String prefix,
            String accessKey,
            String secretKey,
            boolean pathStyle,
            boolean autoCreateBucket,
            Duration connectTimeout,
            Duration requestTimeout,
            int maxRetries,
            long retryBaseDelayMillis) {

        public Config {
            if (endpoint == null || endpoint.isBlank()) {
                throw new IllegalArgumentException("s3 endpoint must not be blank");
            }
            if (bucket == null || bucket.isBlank()) {
                throw new IllegalArgumentException("s3 bucket must not be blank");
            }
            if (accessKey == null || accessKey.isBlank()) {
                throw new IllegalArgumentException("s3 accessKey must not be blank");
            }
            if (secretKey == null || secretKey.isBlank()) {
                throw new IllegalArgumentException("s3 secretKey must not be blank");
            }
            region = (region == null || region.isBlank()) ? "us-east-1" : region.trim();
            prefix = normalizeStorePrefix(prefix);
            connectTimeout = connectTimeout == null ? Duration.ofSeconds(10) : connectTimeout;
            requestTimeout = requestTimeout == null ? Duration.ofSeconds(60) : requestTimeout;
            maxRetries = Math.max(0, maxRetries);
            retryBaseDelayMillis = Math.max(10L, retryBaseDelayMillis);
        }

        public static Config defaults(
                String endpoint,
                String region,
                String bucket,
                String prefix,
                String accessKey,
                String secretKey,
                boolean pathStyle) {
            return new Config(
                    endpoint, region, bucket, prefix, accessKey, secretKey,
                    pathStyle, true, Duration.ofSeconds(10), Duration.ofSeconds(60), 3, 200L);
        }

        @Override
        public String toString() {
            return "S3ArchiveStore.Config{endpoint=" + endpoint
                    + ", region=" + region
                    + ", bucket=" + bucket
                    + ", prefix=" + prefix
                    + ", pathStyle=" + pathStyle
                    + ", accessKey=***, secretKey=***}";
        }
    }

    private final Config config;
    private final URI baseEndpoint;
    private final HttpClient httpClient;

    public S3ArchiveStore(Config config) throws IOException {
        this.config = Objects.requireNonNull(config, "config");
        this.baseEndpoint = parseBaseEndpoint(config.endpoint());
        this.httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        if (config.autoCreateBucket()) {
            try {
                ensureBucketExists();
            } catch (IOException | RuntimeException ex) {
                try {
                    httpClient.close();
                } catch (RuntimeException suppressed) {
                    ex.addSuppressed(suppressed);
                }
                throw ex;
            }
        }
    }

    @Override
    public void putObject(String key, InputStream content, long contentLength, String expectedSha256)
            throws IOException {
        Objects.requireNonNull(content, "content");
        validateObjectKey(key);
        if (contentLength < 0L) {
            throw new IllegalArgumentException("contentLength must be non-negative: " + contentLength);
        }
        String normalizedSha = validateSha256(expectedSha256);

        if (checkExistingMatchesOrThrow(key, normalizedSha)) {
            return;
        }

        if (contentLength == 0L) {
            if (!EMPTY_PAYLOAD_SHA256.equals(normalizedSha)) {
                throw new IOException("empty object sha256 mismatch for key=" + key);
            }
            executePutWithConflictCheck(key, normalizedSha, HttpRequest.BodyPublishers::noBody, true);
            return;
        }

        if (contentLength <= SMALL_BUFFER_THRESHOLD_BYTES) {
            byte[] payload = readExactAndVerify(content, (int) contentLength, normalizedSha, key);
            executePutWithConflictCheck(key, normalizedSha, () -> HttpRequest.BodyPublishers.ofByteArray(payload), true);
            return;
        }

        // 大流式输入：绝不整体读入 byte[]，使用固定长度流式 Publisher
        final boolean[] consumed = {false};
        Supplier<HttpRequest.BodyPublisher> streamSupplier = () -> {
            if (consumed[0]) {
                throw new IllegalStateException("non-rewindable large InputStream cannot be retried");
            }
            consumed[0] = true;
            return HttpRequest.BodyPublishers.fromPublisher(
                    HttpRequest.BodyPublishers.ofInputStream(() -> content), contentLength);
        };
        executePutWithConflictCheck(key, normalizedSha, streamSupplier, false);
    }

    @Override
    public void putFile(String key, Path file, String expectedSha256) throws IOException {
        Objects.requireNonNull(file, "file");
        validateObjectKey(key);
        String normalizedSha = validateSha256(expectedSha256);

        if (checkExistingMatchesOrThrow(key, normalizedSha)) {
            return;
        }

        long size = Files.size(file);
        if (size == 0L) {
            if (!EMPTY_PAYLOAD_SHA256.equals(normalizedSha)) {
                throw new IOException("empty file sha256 mismatch for key=" + key);
            }
            executePutWithConflictCheck(key, normalizedSha, HttpRequest.BodyPublishers::noBody, true);
            return;
        }

        Supplier<HttpRequest.BodyPublisher> filePublisher = () -> {
            try {
                return HttpRequest.BodyPublishers.ofFile(file);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        };
        executePutWithConflictCheck(key, normalizedSha, filePublisher, true);
    }

    @Override
    public void putFileSlice(String key, Path file, long length, String expectedSha256) throws IOException {
        Objects.requireNonNull(file, "file");
        validateObjectKey(key);
        if (length < 0L) {
            throw new IllegalArgumentException("length must be non-negative: " + length);
        }
        long fileSize = Files.size(file);
        if (length > fileSize) {
            throw new IOException("slice length " + length + " exceeds file size " + fileSize);
        }
        if (length == fileSize) {
            putFile(key, file, expectedSha256);
            return;
        }
        String normalizedSha = validateSha256(expectedSha256);
        if (checkExistingMatchesOrThrow(key, normalizedSha)) {
            return;
        }
        if (length == 0L) {
            if (!EMPTY_PAYLOAD_SHA256.equals(normalizedSha)) {
                throw new IOException("empty slice sha256 mismatch for key=" + key);
            }
            executePutWithConflictCheck(key, normalizedSha, HttpRequest.BodyPublishers::noBody, true);
            return;
        }

        // 文件前缀切片：每次重试重新打开定长文件流，零堆内存 OOM + 精确 Content-Length + 支持安全重试
        Supplier<HttpRequest.BodyPublisher> slicePublisher = () -> HttpRequest.BodyPublishers.fromPublisher(
                HttpRequest.BodyPublishers.ofInputStream(() -> {
                    try {
                        return new BoundedFileInputStream(Files.newInputStream(file), length);
                    } catch (IOException ex) {
                        throw new UncheckedIOException(ex);
                    }
                }),
                length);
        executePutWithConflictCheck(key, normalizedSha, slicePublisher, true);
    }

    @Override
    public InputStream openObject(String key) throws IOException {
        validateObjectKey(key);
        String fullKey = fullObjectKey(key);
        HttpResponse<InputStream> resp = sendWithRetry(
                "GET", fullKey, Map.of(), Map.of(), EMPTY_PAYLOAD_SHA256,
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.ofInputStream(), true);
        int status = resp.statusCode();
        if (status == 200) {
            return resp.body();
        }
        closeQuietly(resp.body());
        if (status == 404) {
            throw new NoSuchFileException("s3 archive object not found: " + key);
        }
        throw new IOException("S3 GET failed for key=" + key + " status=" + status);
    }

    @Override
    public boolean exists(String key) throws IOException {
        validateObjectKey(key);
        String fullKey = fullObjectKey(key);
        HttpResponse<Void> resp = sendWithRetry(
                "HEAD", fullKey, Map.of(), Map.of(), EMPTY_PAYLOAD_SHA256,
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.discarding(), true);
        int status = resp.statusCode();
        if (status == 200) {
            return true;
        }
        if (status == 404) {
            return false;
        }
        throw new IOException("S3 HEAD failed for key=" + key + " status=" + status);
    }

    @Override
    public List<String> listKeys(String prefix) throws IOException {
        String normalized = normalizeListPrefix(prefix);
        String fullPrefix = config.prefix() + normalized;
        List<String> keys = new ArrayList<>();
        String continuationToken = null;
        while (true) {
            Map<String, String> query = new LinkedHashMap<>();
            query.put("list-type", "2");
            if (!fullPrefix.isEmpty()) {
                query.put("prefix", fullPrefix);
            }
            if (continuationToken != null && !continuationToken.isEmpty()) {
                query.put("continuation-token", continuationToken);
            }
            HttpResponse<byte[]> resp = sendWithRetry(
                    "GET", null, query, Map.of(), EMPTY_PAYLOAD_SHA256,
                    HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.ofByteArray(), true);
            int status = resp.statusCode();
            if (status == 404) {
                return List.of();
            }
            if (status != 200) {
                throw new IOException("S3 ListObjectsV2 failed status=" + status);
            }
            ListPage page = parseListObjectsV2(resp.body());
            for (String rawKey : page.keys()) {
                if (rawKey.startsWith(config.prefix())) {
                    String stripped = rawKey.substring(config.prefix().length());
                    if (!stripped.isEmpty()) {
                        keys.add(stripped);
                    }
                }
            }
            if (!page.truncated() || page.nextContinuationToken() == null || page.nextContinuationToken().isEmpty()) {
                break;
            }
            continuationToken = page.nextContinuationToken();
        }
        keys.sort(Comparator.naturalOrder());
        return List.copyOf(keys);
    }

    @Override
    public void deleteObject(String key) throws IOException {
        validateObjectKey(key);
        String fullKey = fullObjectKey(key);
        HttpResponse<Void> resp = sendWithRetry(
                "DELETE", fullKey, Map.of(), Map.of(), EMPTY_PAYLOAD_SHA256,
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.discarding(), true);
        int status = resp.statusCode();
        if (status == 204 || status == 200 || status == 404) {
            return;
        }
        throw new IOException("S3 DELETE failed for key=" + key + " status=" + status);
    }

    @Override
    public String backendType() {
        return "s3";
    }

    @Override
    public String locationDescription() {
        String base = "s3://" + config.bucket() + (config.prefix().isEmpty() ? "" : "/" + config.prefix());
        return base + " (" + sanitizedEndpoint() + ")";
    }

    @Override
    public void close() {
        httpClient.close();
    }

    /** 检查对象是否已存在；同 SHA-256 返回 {@code true}（幂等跳过），异内容抛 {@link ArchiveConflictException}。 */
    private boolean checkExistingMatchesOrThrow(String key, String expectedSha256) throws IOException {
        String fullKey = fullObjectKey(key);
        HttpResponse<Void> head = sendWithRetry(
                "HEAD", fullKey, Map.of(), Map.of(), EMPTY_PAYLOAD_SHA256,
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.discarding(), true);
        int status = head.statusCode();
        if (status == 404) {
            return false;
        }
        if (status != 200) {
            throw new IOException("S3 HEAD pre-check failed for key=" + key + " status=" + status);
        }
        Optional<String> metaSha = head.headers().firstValue(HEADER_META_SHA256);
        if (metaSha.isPresent() && !metaSha.get().isBlank()) {
            String remoteSha = metaSha.get().trim().toLowerCase(Locale.ROOT);
            if (remoteSha.equals(expectedSha256)) {
                return true;
            }
            throw new ArchiveConflictException("s3 archive object already exists with conflicting sha256 for key="
                    + key + " (existing=" + remoteSha + ", expected=" + expectedSha256 + ")");
        }
        // 若对象缺少自定义头，降级流式计算远端对象 SHA-256 严格比对
        String actualRemoteSha = computeRemoteSha256(key);
        if (actualRemoteSha.equals(expectedSha256)) {
            return true;
        }
        throw new ArchiveConflictException("s3 archive object already exists with conflicting content for key="
                + key + " (existing=" + actualRemoteSha + ", expected=" + expectedSha256 + ")");
    }

    private void executePutWithConflictCheck(
            String key,
            String normalizedSha,
            Supplier<HttpRequest.BodyPublisher> bodySupplier,
            boolean retryableBody) throws IOException {
        String fullKey = fullObjectKey(key);
        Map<String, String> extraHeaders = new LinkedHashMap<>();
        extraHeaders.put(HEADER_META_SHA256, normalizedSha);
        extraHeaders.put("content-type", "application/octet-stream");

        HttpResponse<byte[]> resp = sendWithRetry(
                "PUT", fullKey, Map.of(), extraHeaders, normalizedSha,
                bodySupplier, HttpResponse.BodyHandlers.ofByteArray(), retryableBody);
        int status = resp.statusCode();
        if (status == 200 || status == 201 || status == 204) {
            return;
        }
        if (status == 412 || status == 409) {
            // 并发写入或条件头冲突：二次 HEAD 核验同内容幂等、异内容抛 ArchiveConflictException
            if (checkExistingMatchesOrThrow(key, normalizedSha)) {
                return;
            }
        }
        throw new IOException("S3 PUT failed for key=" + key + " status=" + status);
    }

    private void ensureBucketExists() throws IOException {
        HttpResponse<Void> head = sendWithRetry(
                "HEAD", null, Map.of(), Map.of(), EMPTY_PAYLOAD_SHA256,
                HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.discarding(), true);
        if (head.statusCode() == 200) {
            return;
        }
        if (head.statusCode() != 404) {
            throw new IOException("S3 bucket HEAD failed for bucket=" + config.bucket()
                    + " status=" + head.statusCode());
        }
        HttpResponse<byte[]> put;
        if ("us-east-1".equalsIgnoreCase(config.region())) {
            put = sendWithRetry(
                    "PUT", null, Map.of(), Map.of(), EMPTY_PAYLOAD_SHA256,
                    HttpRequest.BodyPublishers::noBody, HttpResponse.BodyHandlers.ofByteArray(), true);
        } else {
            // AWS S3 / 兼容对象存储规范：非 us-east-1 建桶须携带 LocationConstraint XML（v6.5.2 P1-09）
            String escapedRegion = config.region()
                    .replace("&", "&amp;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;");
            byte[] xmlBody = ("<CreateBucketConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                    + "<LocationConstraint>" + escapedRegion + "</LocationConstraint>"
                    + "</CreateBucketConfiguration>").getBytes(StandardCharsets.UTF_8);
            String xmlSha = sha256Hex(xmlBody);
            put = sendWithRetry(
                    "PUT", null, Map.of(), Map.of("content-type", "application/xml"), xmlSha,
                    () -> HttpRequest.BodyPublishers.ofByteArray(xmlBody),
                    HttpResponse.BodyHandlers.ofByteArray(), true);
        }
        int status = put.statusCode();
        if (status == 200 || status == 204 || status == 409) {
            return;
        }
        throw new IOException("S3 auto-create bucket failed for bucket=" + config.bucket() + " status=" + status);
    }

    private <T> HttpResponse<T> sendWithRetry(
            String method,
            String fullObjectKey,
            Map<String, String> queryParams,
            Map<String, String> extraHeaders,
            String payloadSha256,
            Supplier<HttpRequest.BodyPublisher> bodySupplier,
            HttpResponse.BodyHandler<T> bodyHandler,
            boolean retryableBody) throws IOException {
        int maxAttempts = retryableBody ? (config.maxRetries() + 1) : 1;
        IOException lastIo = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpRequest request = buildSignedRequest(
                        method, fullObjectKey, queryParams, extraHeaders, payloadSha256, bodySupplier.get());
                HttpResponse<T> response = httpClient.send(request, bodyHandler);
                int status = response.statusCode();
                if (isRetryableStatus(status) && attempt < maxAttempts) {
                    closeResponseBodyIfStream(response);
                    backoffSleep(attempt);
                    continue;
                }
                return response;
            } catch (UncheckedIOException uio) {
                lastIo = uio.getCause();
                if (attempt >= maxAttempts) {
                    throw lastIo;
                }
                backoffSleep(attempt);
            } catch (IOException io) {
                lastIo = io;
                if (attempt >= maxAttempts) {
                    throw io;
                }
                backoffSleep(attempt);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("S3 request interrupted", ie);
            }
        }
        throw lastIo != null ? lastIo : new IOException("S3 request failed after retries");
    }

    private HttpRequest buildSignedRequest(
            String method,
            String fullObjectKey,
            Map<String, String> queryParams,
            Map<String, String> extraHeaders,
            String payloadSha256,
            HttpRequest.BodyPublisher bodyPublisher) throws IOException {
        Instant now = Instant.now();
        String amzDate = AMZ_DATE_FMT.format(now);
        String dateStamp = DATE_STAMP_FMT.format(now);

        TargetAddress addr = resolveTargetAddress(fullObjectKey, queryParams);

        TreeMap<String, String> signedHeadersMap = new TreeMap<>();
        signedHeadersMap.put("host", addr.hostHeader());
        signedHeadersMap.put(HEADER_CONTENT_SHA256, payloadSha256);
        signedHeadersMap.put(HEADER_DATE, amzDate);
        for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
            String lowerName = entry.getKey().toLowerCase(Locale.ROOT).trim();
            if (!"host".equals(lowerName)) {
                signedHeadersMap.put(lowerName, entry.getValue().trim());
            }
        }

        StringBuilder canonicalHeaders = new StringBuilder();
        StringBuilder signedHeaderNames = new StringBuilder();
        for (Map.Entry<String, String> entry : signedHeadersMap.entrySet()) {
            canonicalHeaders.append(entry.getKey()).append(':').append(entry.getValue()).append('\n');
            if (!signedHeaderNames.isEmpty()) {
                signedHeaderNames.append(';');
            }
            signedHeaderNames.append(entry.getKey());
        }

        String canonicalRequest = method + "\n"
                + addr.canonicalUri() + "\n"
                + addr.canonicalQuery() + "\n"
                + canonicalHeaders + "\n"
                + signedHeaderNames + "\n"
                + payloadSha256;

        String credentialScope = dateStamp + "/" + config.region() + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n"
                + amzDate + "\n"
                + credentialScope + "\n"
                + sha256Hex(canonicalRequest.getBytes(StandardCharsets.UTF_8));

        byte[] signingKey = deriveSigningKey(config.secretKey(), dateStamp, config.region(), "s3");
        String signature = HexFormat.of().formatHex(hmacSha256(signingKey, stringToSign));
        String authorization = "AWS4-HMAC-SHA256 Credential=" + config.accessKey() + "/" + credentialScope
                + ", SignedHeaders=" + signedHeaderNames
                + ", Signature=" + signature;

        HttpRequest.Builder builder = HttpRequest.newBuilder(addr.uri())
                .timeout(config.requestTimeout())
                .method(method, bodyPublisher)
                .header(HEADER_CONTENT_SHA256, payloadSha256)
                .header(HEADER_DATE, amzDate)
                .header("Authorization", authorization);
        for (Map.Entry<String, String> entry : extraHeaders.entrySet()) {
            builder.header(entry.getKey(), entry.getValue());
        }
        return builder.build();
    }

    private TargetAddress resolveTargetAddress(String fullObjectKey, Map<String, String> queryParams)
            throws IOException {
        String scheme = baseEndpoint.getScheme();
        String baseHost = baseEndpoint.getHost();
        int port = baseEndpoint.getPort();
        String host = config.pathStyle() ? baseHost : (config.bucket() + "." + baseHost);
        String hostHeader = formatHostHeader(scheme, host, port);

        StringBuilder path = new StringBuilder();
        String basePath = baseEndpoint.getRawPath();
        if (basePath != null && !basePath.isEmpty() && !"/".equals(basePath)) {
            String trimmed = basePath.endsWith("/") ? basePath.substring(0, basePath.length() - 1) : basePath;
            path.append(trimmed);
        }
        if (config.pathStyle()) {
            path.append('/').append(awsUriEncode(config.bucket(), true));
        }
        if (fullObjectKey != null && !fullObjectKey.isEmpty()) {
            path.append('/').append(awsUriEncode(fullObjectKey, false));
        }
        String canonicalUri = path.isEmpty() ? "/" : path.toString();

        String canonicalQuery = buildCanonicalQuery(queryParams);
        String fullUriStr = scheme + "://" + hostHeader + canonicalUri
                + (canonicalQuery.isEmpty() ? "" : "?" + canonicalQuery);
        return new TargetAddress(URI.create(fullUriStr), hostHeader, canonicalUri, canonicalQuery);
    }

    private String computeRemoteSha256(String key) throws IOException {
        MessageDigest digest = sha256Digest();
        byte[] buf = new byte[STREAM_VERIFY_BUFFER_BYTES];
        try (InputStream in = openObject(key)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                digest.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private String fullObjectKey(String key) {
        return config.prefix() + key;
    }

    private String sanitizedEndpoint() {
        String scheme = baseEndpoint.getScheme();
        String hostHeader = formatHostHeader(scheme, baseEndpoint.getHost(), baseEndpoint.getPort());
        return scheme + "://" + hostHeader;
    }

    private void backoffSleep(int attempt) throws IOException {
        long shift = Math.min(attempt - 1, 6);
        long delayMs = config.retryBaseDelayMillis() * (1L << shift);
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("S3 retry sleep interrupted", ie);
        }
    }

    private static boolean isRetryableStatus(int status) {
        return status == 429 || status == 408 || (status >= 500 && status <= 599);
    }

    private static void closeResponseBodyIfStream(HttpResponse<?> response) {
        if (response.body() instanceof InputStream in) {
            closeQuietly(in);
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ex) {
                log.debug("Failed closing S3 response stream: {}", ex.getMessage());
            }
        }
    }

    private static ListPage parseListObjectsV2(byte[] xmlBytes) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            Document doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xmlBytes));
            doc.getDocumentElement().normalize();

            List<String> keys = new ArrayList<>();
            NodeList contents = doc.getElementsByTagName("Contents");
            for (int i = 0; i < contents.getLength(); i++) {
                Node item = contents.item(i);
                NodeList children = item.getChildNodes();
                for (int j = 0; j < children.getLength(); j++) {
                    Node child = children.item(j);
                    if ("Key".equals(child.getNodeName())) {
                        String key = child.getTextContent();
                        if (key != null && !key.isEmpty()) {
                            keys.add(key);
                        }
                    }
                }
            }
            boolean truncated = "true".equalsIgnoreCase(firstTagText(doc, "IsTruncated"));
            String nextToken = firstTagText(doc, "NextContinuationToken");
            return new ListPage(keys, truncated, nextToken);
        } catch (Exception ex) {
            throw new IOException("Failed to parse S3 ListObjectsV2 XML response: " + ex.getMessage(), ex);
        }
    }

    private static String firstTagText(Document doc, String tagName) {
        NodeList list = doc.getElementsByTagName(tagName);
        if (list.getLength() == 0) {
            return null;
        }
        String text = list.item(0).getTextContent();
        return text == null ? null : text.trim();
    }

    private static byte[] readExactAndVerify(InputStream in, int length, String expectedSha256, String key)
            throws IOException {
        byte[] buf = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(buf, offset, length - offset);
            if (n == -1) {
                throw new IOException("archive putObject length mismatch for key=" + key
                        + ": expected " + length + " bytes, read " + offset);
            }
            offset += n;
        }
        if (in.read() != -1) {
            throw new IOException("archive putObject stream longer than expected " + length + " bytes for key=" + key);
        }
        String actualSha = sha256Hex(buf);
        if (!actualSha.equals(expectedSha256)) {
            throw new IOException("archive putObject sha256 mismatch for key=" + key
                    + ": expected " + expectedSha256 + ", actual " + actualSha);
        }
        return buf;
    }

    private static URI parseBaseEndpoint(String endpoint) {
        URI uri = URI.create(endpoint.trim());
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("s3 endpoint must use http or https scheme: " + endpoint);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("s3 endpoint missing host: " + endpoint);
        }
        return uri;
    }

    private static String formatHostHeader(String scheme, String host, int port) {
        boolean defaultPort = port == -1
                || ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
        return defaultPort ? host : (host + ":" + port);
    }

    private static String buildCanonicalQuery(Map<String, String> queryParams) {
        if (queryParams == null || queryParams.isEmpty()) {
            return "";
        }
        TreeMap<String, String> encoded = new TreeMap<>();
        for (Map.Entry<String, String> entry : queryParams.entrySet()) {
            encoded.put(awsUriEncode(entry.getKey(), true), awsUriEncode(entry.getValue(), true));
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : encoded.entrySet()) {
            if (!sb.isEmpty()) {
                sb.append('&');
            }
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    static String awsUriEncode(String value, boolean encodeSlash) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length + 16);
        for (byte raw : bytes) {
            int ch = raw & 0xFF;
            if ((ch >= 'A' && ch <= 'Z')
                    || (ch >= 'a' && ch <= 'z')
                    || (ch >= '0' && ch <= '9')
                    || ch == '_' || ch == '-' || ch == '~' || ch == '.') {
                sb.append((char) ch);
            } else if (ch == '/' && !encodeSlash) {
                sb.append('/');
            } else {
                sb.append('%');
                sb.append(Character.toUpperCase(Character.forDigit((ch >>> 4) & 0xF, 16)));
                sb.append(Character.toUpperCase(Character.forDigit(ch & 0xF, 16)));
            }
        }
        return sb.toString();
    }

    private static byte[] deriveSigningKey(String secretKey, String dateStamp, String region, String service)
            throws IOException {
        byte[] kSecret = ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8);
        byte[] kDate = hmacSha256(kSecret, dateStamp);
        byte[] kRegion = hmacSha256(kDate, region);
        byte[] kService = hmacSha256(kRegion, service);
        return hmacSha256(kService, "aws4_request");
    }

    private static byte[] hmacSha256(byte[] key, String data) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            throw new IOException("HMAC-SHA256 signing failed", ex);
        }
    }

    private static String sha256Hex(byte[] data) {
        return HexFormat.of().formatHex(sha256Digest().digest(data));
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("JDK missing SHA-256", ex);
        }
    }

    private static String normalizeStorePrefix(String rawPrefix) {
        if (rawPrefix == null || rawPrefix.isBlank()) {
            return "";
        }
        String p = rawPrefix.trim().replace('\\', '/');
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        if (p.contains("..") || p.contains("//")) {
            throw new IllegalArgumentException("unsafe s3 prefix: " + rawPrefix);
        }
        if (!p.isEmpty() && !p.endsWith("/")) {
            p = p + "/";
        }
        return p;
    }

    private static String normalizeListPrefix(String prefix) throws IOException {
        if (prefix == null || prefix.isEmpty()) {
            return "";
        }
        if (prefix.startsWith("/") || prefix.contains("\\") || prefix.contains("..")) {
            throw new IOException("unsafe archive prefix: " + prefix);
        }
        return prefix;
    }

    private static void validateObjectKey(String key) throws IOException {
        if (key == null || key.isBlank()) {
            throw new IOException("archive object key must not be blank");
        }
        if (key.startsWith("/") || key.endsWith("/") || key.contains("\\") || key.contains("..")
                || key.contains("//")) {
            throw new IOException("unsafe archive object key: " + key);
        }
    }

    private static String validateSha256(String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            throw new IllegalArgumentException("expectedSha256 required");
        }
        String lower = sha256.trim().toLowerCase(Locale.ROOT);
        if (lower.length() != 64) {
            throw new IllegalArgumentException("expectedSha256 must be 64 hex chars");
        }
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                throw new IllegalArgumentException("expectedSha256 contains non-hex char");
            }
        }
        return lower;
    }

    private record TargetAddress(URI uri, String hostHeader, String canonicalUri, String canonicalQuery) {
    }

    private record ListPage(List<String> keys, boolean truncated, String nextContinuationToken) {
    }
}
