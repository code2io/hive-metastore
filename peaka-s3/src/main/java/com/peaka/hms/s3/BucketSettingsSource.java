package com.peaka.hms.s3;

import java.io.IOException;
import java.util.Optional;

public interface BucketSettingsSource
{
    /**
     * The bucket's settings, or empty when nobody registered it.
     *
     * @throws IOException when the answer could not be had; never read as "not registered"
     */
    Optional<BucketSettings> get(String bucket)
            throws IOException;
}
