package com.docukore.cabinet.patient.document;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.nio.file.Path;

/**
 * Literal installation storage settings; deployment mode alone selects the durable provider.
 * @param local LOCAL durable filesystem settings
 * @param s3 HOSTED private S3 settings
 * @param scratchRoot absolute protected temporary spool directory, never HOSTED durable storage
 */
@ConfigurationProperties("docukore.documents")
public record DocumentStorageProperties(Local local, S3 s3, Path scratchRoot)
{
    /**
     * LOCAL persistent storage.
     * @param root absolute protected originals directory
     */
    public record Local(Path root)
    {
    }

    /**
     * HOSTED SDK settings. Without an explicit credential pair the SDK uses its default chain.
     * @param bucket private bucket name
     * @param region S3 signing region
     * @param prefix installation-owned key prefix
     * @param endpoint optional trusted HTTPS service origin (no bucket or credentials)
     * @param accessKey optional access key ID
     * @param secretKey corresponding secret access key
     */
    public record S3(String bucket, String region, String prefix, String endpoint, String accessKey, String secretKey)
    {
        public S3
        {
            endpoint = validatedEndpoint(endpoint);
            accessKey = accessKey != null && accessKey.isBlank() ? null : accessKey;
            secretKey = secretKey != null && secretKey.isBlank() ? null : secretKey;
            if ((accessKey == null) != (secretKey == null))
            {
                throw new IllegalArgumentException(
                    "Set both DOCUKORE_DOCUMENTS_S3_access_key and DOCUKORE_DOCUMENTS_S3_secret_key or neither.");
            }
        }

        private static String validatedEndpoint(String value)
        {
            if (value == null || value.isBlank())
            {
                return null;
            }
            try
            {
                URI uri = URI.create(value);
                if ("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null && uri.getRawFragment() == null
                    && (uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))
                    && uri.getPort() != 0 && uri.getPort() <= 65535)
                {
                    return value;
                }
            } catch (IllegalArgumentException ignored)
            {
                // The URI parser includes the input in its exception; do not retain or print it.
            }
            throw new IllegalArgumentException("DOCUKORE_DOCUMENTS_S3_ENDPOINT must be an HTTPS service origin with "
                + "no credentials, bucket path, query or fragment.");
        }

        @Override
        public String toString()
        {
            return "S3[redacted]";
        }
    }

    @Override
    public String toString()
    {
        return "DocumentStorageProperties[redacted]";
    }
}
