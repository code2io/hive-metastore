package com.peaka.hms.s3;

import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.s3a.S3ClientFactory.S3ClientCreationParameters;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.exception.SdkClientException;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PeakaS3ClientFactoryTest
{
    private final Map<String, BucketSettings> buckets = new ConcurrentHashMap<>();

    private PeakaS3ClientFactory factory(boolean requireRegistered)
    {
        PeakaS3ClientFactory factory = new PeakaS3ClientFactory(bucket -> Optional.ofNullable(buckets.get(bucket)));
        Configuration conf = new Configuration(false);
        conf.setBoolean(PeakaS3ClientFactory.REQUIRE_REGISTERED_BUCKET, requireRegistered);
        factory.setConf(conf);
        return factory;
    }

    @Test
    void aRegisteredBucketGetsItsOwnEndpointRegionAndKey()
            throws IOException
    {
        buckets.put("customer-minio", new BucketSettings("AK", "SK", null, "http://minio.customer:9000", "us-east-1", true));
        S3ClientCreationParameters parameters = new S3ClientCreationParameters()
                .withEndpoint("https://storage.googleapis.com")
                .withRegion("europe-west3")
                .withPathStyleAccess(false);

        S3ClientCreationParameters applied = factory(true).apply(URI.create("s3a://customer-minio/schema/table"), parameters);

        assertEquals("http://minio.customer:9000", applied.getEndpoint());
        assertEquals("us-east-1", applied.getRegion());
        assertTrue(applied.isPathStyleAccess());
        AwsCredentials credentials = applied.getCredentialSet().resolveCredentials();
        assertEquals("AK", credentials.accessKeyId());
        assertEquals("SK", credentials.secretAccessKey());
    }

    @Test
    void anAwsBucketWithoutEndpointUsesTheS3aDefaults()
            throws IOException
    {
        buckets.put("customer-aws", new BucketSettings("AK", "SK", null, null, null, false));
        S3ClientCreationParameters parameters = new S3ClientCreationParameters()
                .withEndpoint("https://storage.googleapis.com")
                .withRegion("europe-west3");

        S3ClientCreationParameters applied = factory(true).apply(URI.create("s3a://customer-aws/x"), parameters);

        assertEquals("", applied.getEndpoint());
        assertEquals(null, applied.getRegion());
    }

    @Test
    void aRotatedKeyIsUsedWithoutANewClient()
            throws IOException
    {
        buckets.put("customer-aws", new BucketSettings("OLD", "SK", null, null, "us-east-2", false));
        S3ClientCreationParameters applied = factory(true).apply(URI.create("s3a://customer-aws/x"), new S3ClientCreationParameters());

        buckets.put("customer-aws", new BucketSettings("NEW", "SK2", "TOKEN", null, "us-east-2", false));

        AwsCredentials credentials = applied.getCredentialSet().resolveCredentials();
        assertInstanceOf(AwsSessionCredentials.class, credentials);
        assertEquals("NEW", credentials.accessKeyId());
    }

    @Test
    void aBucketTakenAwayStopsSigning()
            throws IOException
    {
        buckets.put("customer-aws", new BucketSettings("AK", "SK", null, null, "us-east-2", false));
        S3ClientCreationParameters applied = factory(true).apply(URI.create("s3a://customer-aws/x"), new S3ClientCreationParameters());

        buckets.remove("customer-aws");

        assertThrows(SdkClientException.class, () -> applied.getCredentialSet().resolveCredentials());
    }

    @Test
    void anUnregisteredBucketIsRefusedByDefault()
    {
        IOException e = assertThrows(IOException.class,
                () -> factory(true).apply(URI.create("s3a://somebody-else/x"), new S3ClientCreationParameters()));
        assertTrue(e.getMessage().contains("somebody-else"));
    }

    @Test
    void anUnregisteredBucketKeepsTheConfigurationWhenAllowed()
            throws IOException
    {
        S3ClientCreationParameters parameters = new S3ClientCreationParameters()
                .withEndpoint("https://storage.googleapis.com")
                .withRegion("europe-west3");

        S3ClientCreationParameters applied = factory(false).apply(URI.create("s3a://peaka-own/x"), parameters);

        assertSame(parameters, applied);
        assertEquals("https://storage.googleapis.com", applied.getEndpoint());
    }

    @Test
    void credentialsNeverShowTheKey()
            throws IOException
    {
        buckets.put("customer-aws", new BucketSettings("AK", "SECRET", null, null, null, false));
        S3ClientCreationParameters applied = factory(true).apply(URI.create("s3a://customer-aws/x"), new S3ClientCreationParameters());

        assertFalse(applied.getCredentialSet().toString().contains("SECRET"));
    }
}
