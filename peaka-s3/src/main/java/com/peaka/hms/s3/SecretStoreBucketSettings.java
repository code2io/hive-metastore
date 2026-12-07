package com.peaka.hms.s3;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;

/**
 * Bucket settings kept in Peaka's secret store, one entry per bucket under
 * {@code <key>} at path {@code /buckets/<bucket>}:
 * <pre>{"accessKey": "...", "secretKey": "...", "endpoint": "...", "region": "...", "pathStyleAccess": false}</pre>
 * or, for a bucket that belongs to a project's External Storage, a pointer to the connection
 * that holds the keys:
 * <pre>{"projectId": "...", "connectionId": "..."}</pre>
 * The pointer is followed to key {@code secret.apps.<projectId>} at path
 * {@code /connections/<connectionId>}, and the keys are read from its {@code credential}, so a
 * key the customer changes in Studio reaches the metastore without a second copy.
 * <p>
 * Answers are kept for {@code ttl}, so a rotated key is picked up within that time without a
 * restart. When the store cannot be reached after that, the last answer keeps serving until
 * {@code staleFor} has passed as well: a short outage of the store should not stop a metastore
 * that already knew the bucket. A bucket the store does not know is asked about again after
 * {@code missingTtl}.
 */
public final class SecretStoreBucketSettings
        implements BucketSettingsSource
{
    private static final Logger log = LoggerFactory.getLogger(SecretStoreBucketSettings.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final URI storeUrl;
    private final String key;
    private final Duration ttl;
    private final Duration missingTtl;
    private final Duration staleFor;
    private final Duration requestTimeout;
    private final Clock clock;
    private final HttpClient client;
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    private record Entry(Optional<BucketSettings> settings, Instant fetchedAt) {}

    public SecretStoreBucketSettings(URI storeUrl, String key, Duration ttl, Duration missingTtl, Duration staleFor, Duration requestTimeout, Clock clock)
    {
        this.storeUrl = requireNonNull(storeUrl, "storeUrl is null");
        this.key = requireNonNull(key, "key is null");
        this.ttl = requireNonNull(ttl, "ttl is null");
        this.missingTtl = requireNonNull(missingTtl, "missingTtl is null");
        this.staleFor = requireNonNull(staleFor, "staleFor is null");
        this.requestTimeout = requireNonNull(requestTimeout, "requestTimeout is null");
        this.clock = requireNonNull(clock, "clock is null");
        this.client = HttpClient.newBuilder().connectTimeout(requestTimeout).build();
    }

    @Override
    public Optional<BucketSettings> get(String bucket)
            throws IOException
    {
        requireNonNull(bucket, "bucket is null");
        Instant now = clock.instant();
        Entry cached = entries.get(bucket);
        if (cached != null && now.isBefore(cached.fetchedAt().plus(cached.settings().isPresent() ? ttl : missingTtl))) {
            return cached.settings();
        }
        try {
            Optional<BucketSettings> fresh = fetch(bucket);
            entries.put(bucket, new Entry(fresh, now));
            return fresh;
        }
        catch (IOException e) {
            if (cached != null && cached.settings().isPresent() && now.isBefore(cached.fetchedAt().plus(ttl).plus(staleFor))) {
                log.warn("Secret store did not answer for bucket {}; using the settings read at {}", bucket, cached.fetchedAt(), e);
                return cached.settings();
            }
            throw e;
        }
    }

    private Optional<BucketSettings> fetch(String bucket)
            throws IOException
    {
        Optional<JsonNode> entry = read(key, "/buckets/" + bucket, bucket);
        if (entry.isEmpty()) {
            return Optional.empty();
        }
        JsonNode node = entry.get();
        String projectId = text(node, "projectId");
        String connectionId = text(node, "connectionId");
        if (projectId != null || connectionId != null) {
            if (projectId == null || connectionId == null) {
                throw new IOException("Bucket " + bucket + " points to a connection without both projectId and connectionId");
            }
            JsonNode connection = read("secret.apps." + projectId, "/connections/" + connectionId, bucket)
                    .orElseThrow(() -> new IOException("Bucket " + bucket + " points to connection " + connectionId + " of project " + projectId + ", which the secret store does not have"));
            JsonNode credential = connection.get("credential");
            if (credential == null || !credential.isObject()) {
                throw new IOException("Connection " + connectionId + " of bucket " + bucket + " has no credential");
            }
            // an External Storage uses path-style addressing unless it says otherwise, as Trino does
            return Optional.of(settings(bucket, credential, true));
        }
        return Optional.of(settings(bucket, node, false));
    }

    private static BucketSettings settings(String bucket, JsonNode node, boolean pathStyleByDefault)
            throws IOException
    {
        String accessKey = text(node, "accessKey");
        String secretKey = text(node, "secretKey");
        if (accessKey == null || secretKey == null) {
            throw new IOException("Settings of bucket " + bucket + " have no accessKey or secretKey");
        }
        JsonNode pathStyle = node.get("pathStyleAccess");
        return new BucketSettings(
                accessKey,
                secretKey,
                text(node, "sessionToken"),
                text(node, "endpoint"),
                text(node, "region"),
                pathStyle == null || pathStyle.isNull() ? pathStyleByDefault : pathStyle.asBoolean(pathStyleByDefault));
    }

    private Optional<JsonNode> read(String secretKey, String path, String bucket)
            throws IOException
    {
        URI uri = storeUrl.resolve("/secret/" + URLEncoder.encode(secretKey, UTF_8) + "?path=" + URLEncoder.encode(path, UTF_8));
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(requestTimeout).GET().build();
        HttpResponse<String> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofString());
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while reading the settings of bucket " + bucket, e);
        }
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        if (response.statusCode() != 200) {
            throw new IOException("Secret store answered " + response.statusCode() + " for bucket " + bucket);
        }
        String body = response.body();
        // the store answers 200 with an empty body when the path leads nowhere inside an existing key
        if (body == null || body.isBlank() || body.equals("null")) {
            return Optional.empty();
        }
        JsonNode node = MAPPER.readTree(body);
        if (!node.isObject()) {
            throw new IOException("Settings of bucket " + bucket + " are not an object");
        }
        return Optional.of(node);
    }

    private static String text(JsonNode node, String field)
    {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return text.isBlank() ? null : text;
    }
}
