package com.docukore.cabinet.patient.document;

import com.docukore.cabinet.patient.document.OriginalDocumentStorage.Provider;
import com.docukore.infrastructure.configuration.DeploymentProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.retries.DefaultRetryStrategy;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.io.InputStream;

/** Deployment-controlled original storage and attempt-owned scratch; HOSTED never falls back to LOCAL. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DocumentStorageProperties.class)
public class DocumentStorageConfiguration
{
    @Bean
    public DocumentWriterOwnership documentWriterOwnership(DocumentStorageProperties properties)
    {
        return new DocumentWriterOwnership(scratch(properties));
    }

    @Bean
    public OriginalDocumentStorage originalDocumentStorage(DocumentStorageProperties properties,
        DeploymentProperties deployment, DocumentWriterOwnership ownership)
    {
        var provider = deployment.local() ? Provider.FILESYSTEM : Provider.S3;
        try
        {
            var validator = new DocumentUploadValidator();
            if (deployment.local())
            {
                Path root = properties.local() == null || properties.local().root() == null
                    ? installationRoot().resolve("documents") : properties.local().root();
                return new FilesystemOriginalDocumentStorage(root, scratch(properties), validator, ownership);
            }
            var s3 = properties.s3();
            if (s3 == null || s3.bucket() == null || s3.bucket().isBlank() || s3.region() == null
                || s3.region().isBlank() || properties.scratchRoot() == null
                || !properties.scratchRoot().isAbsolute())
            {
                return new UnavailableStorage(provider);
            }
            var client = s3ClientBuilder(s3).build();
            return new S3OriginalDocumentStorage(client, s3.bucket(), s3.prefix() == null ? "" : s3.prefix(),
                properties.scratchRoot(), validator, ownership, DocumentTransferObserver.NONE);
        } catch (RuntimeException exception)
        {
            return new UnavailableStorage(provider);
        }
    }

    static S3ClientBuilder s3ClientBuilder(DocumentStorageProperties.S3 settings)
    {
        var builder = s3ClientBuilder(Region.of(settings.region()));
        if (settings.endpoint() != null)
        {
            builder.endpointOverride(URI.create(settings.endpoint())).forcePathStyle(true);
        }
        if (settings.accessKey() != null)
        {
            builder.credentialsProvider(StaticCredentialsProvider.create(
                AwsBasicCredentials.create(settings.accessKey(), settings.secretKey())));
        }
        return builder;
    }

    static S3ClientBuilder s3ClientBuilder(Region region)
    {
        // One journal entry authorizes one wire dispatch, including CompleteMultipartUpload's embedded errors.
        // The pinned Apache transport also disables automatic HTTP retries and redirects.
        return S3Client.builder().region(region).crossRegionAccessEnabled(false)
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
            .httpClientBuilder(ApacheHttpClient.builder().maxConnections(4)
                .connectionTimeout(Duration.ofSeconds(10)).socketTimeout(Duration.ofMinutes(2)))
            .overrideConfiguration(builder -> builder.retryStrategy(DefaultRetryStrategy.doNotRetry())
                .addExecutionInterceptor(new S3DispatchWitness.Interceptor())
                .apiCallAttemptTimeout(Duration.ofMinutes(5)).apiCallTimeout(Duration.ofMinutes(20)));
    }

    private static Path scratch(DocumentStorageProperties properties)
    {
        return properties.scratchRoot() == null ? installationRoot().resolve("document-scratch")
            : properties.scratchRoot();
    }

    private static Path installationRoot()
    {
        for (Path current = Path.of("").toAbsolutePath(); current != null; current = current.getParent())
        {
            if (Files.isRegularFile(current.resolve("CLAUDE.md")) && Files.isDirectory(current.resolve("backend")))
            {
                return current.resolve(".local");
            }
        }
        String programData = System.getenv("ProgramData");
        if (programData != null && Path.of(programData).isAbsolute())
        {
            return Path.of(programData).resolve("Docukore");
        }
        throw ProtectedDocumentFiles.unavailable();
    }

    /** Missing configuration only disables document operations, not unrelated application startup.
     * @param provider installation-selected provider, even when its storage is unavailable
     */
    private record UnavailableStorage(Provider provider) implements OriginalDocumentStorage
    {
        @Override
        public Candidate prepare(UUID cabinetId, UUID documentId)
        {
            throw ProtectedDocumentFiles.unavailable();
        }

        @Override
        public StagedOriginal stage(InputStream input, Candidate candidate, Long expectedLength)
        {
            throw ProtectedDocumentFiles.unavailable();
        }

        @Override
        public Receipt publish(Candidate candidate, StagedOriginal original)
        {
            throw ProtectedDocumentFiles.unavailable();
        }

        @Override
        public InputStream open(Receipt receipt, long offset, long length)
        {
            throw ProtectedDocumentFiles.unavailable();
        }

        @Override
        public void abort(Candidate candidate)
        {
            throw ProtectedDocumentFiles.unavailable();
        }

        @Override
        public void delete(Receipt receipt)
        {
            throw ProtectedDocumentFiles.unavailable();
        }
    }
}
