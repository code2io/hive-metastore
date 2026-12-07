package com.peaka.hms.s3;

import static java.util.Objects.requireNonNull;

/**
 * How to reach one bucket: where it lives and whose key opens it.
 * <p>
 * {@code endpoint} and {@code region} may be empty: the S3A defaults then apply (AWS, with cross
 * region access). A MinIO or other S3-compatible store names its endpoint and usually wants path
 * style access.
 */
public record BucketSettings(
        String accessKey,
        String secretKey,
        String sessionToken,
        String endpoint,
        String region,
        boolean pathStyleAccess)
{
    public BucketSettings
    {
        requireNonNull(accessKey, "accessKey is null");
        requireNonNull(secretKey, "secretKey is null");
    }

    /** Never the keys: this ends up in logs. */
    @Override
    public String toString()
    {
        return "BucketSettings{endpoint=" + endpoint + ", region=" + region + ", pathStyleAccess=" + pathStyleAccess + "}";
    }
}
