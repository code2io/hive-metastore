package com.peaka.hms.s3;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.s3a.DefaultS3ClientFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3AsyncClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static java.util.Objects.requireNonNull;

/**
 * An S3A client factory that takes a bucket's endpoint, region and key from Peaka's secret store
 * instead of the metastore's own configuration, so one metastore serves buckets that belong to
 * different accounts and stores (AWS, MinIO, ...).
 * <p>
 * Turn it on with {@code fs.s3a.s3.client.factory.impl=com.peaka.hms.s3.PeakaS3ClientFactory} and
 * {@code peaka.s3.secret-store.url}. A bucket the store does not know is refused unless
 * {@code peaka.s3.require-registered-bucket} is {@code false}; then it gets the configuration's
 * own settings, as without this factory.
 * <p>
 * The key is read again through the cache on every signing, so a rotated key is used within
 * {@code peaka.s3.cache-ttl} without a restart; endpoint and region are fixed for the life of the
 * filesystem instance.
 */
public class PeakaS3ClientFactory
        extends DefaultS3ClientFactory
{
    public static final String SECRET_STORE_URL = "peaka.s3.secret-store.url";
    public static final String SECRET_STORE_KEY = "peaka.s3.secret-store.key";
    public static final String CACHE_TTL = "peaka.s3.cache-ttl";
    public static final String MISSING_TTL = "peaka.s3.missing-ttl";
    public static final String STALE_FOR = "peaka.s3.stale-for";
    public static final String REQUEST_TIMEOUT = "peaka.s3.request-timeout";
    public static final String REQUIRE_REGISTERED_BUCKET = "peaka.s3.require-registered-bucket";

    private static final Logger log = LoggerFactory.getLogger(PeakaS3ClientFactory.class);

    // one cache per store for the whole process: every filesystem instance shares it
    private static final Map<String, BucketSettingsSource> SOURCES = new ConcurrentHashMap<>();

    private BucketSettingsSource source;

    public PeakaS3ClientFactory() {}

    /** For tests: a source of our own instead of the secret store. */
    PeakaS3ClientFactory(BucketSettingsSource source)
    {
        this.source = requireNonNull(source, "source is null");
    }

    @Override
    public S3Client createS3Client(URI uri, S3ClientCreationParameters parameters)
            throws IOException
    {
        return super.createS3Client(uri, apply(uri, parameters));
    }

    @Override
    public S3AsyncClient createS3AsyncClient(URI uri, S3ClientCreationParameters parameters)
            throws IOException
    {
        return super.createS3AsyncClient(uri, apply(uri, parameters));
    }

    S3ClientCreationParameters apply(URI uri, S3ClientCreationParameters parameters)
            throws IOException
    {
        String bucket = requireNonNull(uri.getHost(), () -> "no bucket in " + uri);
        BucketSettingsSource settingsSource = source();
        BucketSettings settings = settingsSource.get(bucket).orElse(null);
        if (settings == null) {
            if (requireRegisteredBucket()) {
                throw new IOException("Bucket " + bucket + " is not registered with this metastore");
            }
            log.debug("Bucket {} is not registered; using the configuration's settings", bucket);
            return parameters;
        }
        log.info("Bucket {}: {}", bucket, settings);
        return parameters
                .withEndpoint(settings.endpoint() == null ? "" : settings.endpoint())
                .withRegion(settings.region())
                .withPathStyleAccess(settings.pathStyleAccess())
                .withCredentialSet(new BucketCredentials(bucket, settingsSource));
    }

    private boolean requireRegisteredBucket()
    {
        Configuration conf = getConf();
        return conf == null || conf.getBoolean(REQUIRE_REGISTERED_BUCKET, true);
    }

    private synchronized BucketSettingsSource source()
    {
        if (source == null) {
            Configuration conf = requireNonNull(getConf(), "configuration is not set");
            String url = conf.getTrimmed(SECRET_STORE_URL);
            if (url == null || url.isEmpty()) {
                throw new IllegalStateException(SECRET_STORE_URL + " is not set");
            }
            String key = conf.getTrimmed(SECRET_STORE_KEY, "hms-s3");
            Duration ttl = seconds(conf, CACHE_TTL, 300);
            Duration missingTtl = seconds(conf, MISSING_TTL, 30);
            Duration staleFor = seconds(conf, STALE_FOR, 3600);
            Duration timeout = seconds(conf, REQUEST_TIMEOUT, 10);
            source = SOURCES.computeIfAbsent(url + "|" + key, ignored ->
                    new SecretStoreBucketSettings(URI.create(url), key, ttl, missingTtl, staleFor, timeout, Clock.systemUTC()));
        }
        return source;
    }

    private static Duration seconds(Configuration conf, String name, long defaultSeconds)
    {
        return Duration.ofSeconds(conf.getTimeDuration(name, defaultSeconds, java.util.concurrent.TimeUnit.SECONDS));
    }

    /** The bucket's current key, through the source's cache: rotation needs no new client. */
    static final class BucketCredentials
            implements AwsCredentialsProvider
    {
        private final String bucket;
        private final BucketSettingsSource source;

        BucketCredentials(String bucket, BucketSettingsSource source)
        {
            this.bucket = requireNonNull(bucket, "bucket is null");
            this.source = requireNonNull(source, "source is null");
        }

        @Override
        public AwsCredentials resolveCredentials()
        {
            BucketSettings settings;
            try {
                settings = source.get(bucket).orElseThrow(() ->
                        SdkClientException.create("Bucket " + bucket + " is no longer registered with this metastore"));
            }
            catch (IOException e) {
                throw SdkClientException.create("Could not read the key of bucket " + bucket, new UncheckedIOException(e));
            }
            if (settings.sessionToken() != null) {
                return AwsSessionCredentials.create(settings.accessKey(), settings.secretKey(), settings.sessionToken());
            }
            return AwsBasicCredentials.create(settings.accessKey(), settings.secretKey());
        }

        @Override
        public String toString()
        {
            return "BucketCredentials{bucket=" + bucket + "}";
        }
    }
}
