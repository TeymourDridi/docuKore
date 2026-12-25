package com.docukore.infrastructure.configuration;

import com.docukore.cabinet.patient.document.DocumentStorageProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Literal parsing, mode selection and early binding behavior on synthetic configuration only. */
class ApplicationEnvironmentTest
{
    @Test
    void parsesLiteralQuotesBlankCommentsBomAndMetacharacters()
    {
        Map<String, String> values = EnvFile.parse(
            "﻿# comment\n\n KEY = 'a$${user.home}#=\\b' \nEMPTY=\nQ=\" spaced \"\n");
        assertEquals("a$${user.home}#=\\b", values.get("KEY"));
        assertEquals("", values.get("EMPTY"));
        assertEquals(" spaced ", values.get("Q"));
    }

    @Test
    void rejectsMalformedAssignmentsDuplicatesControlsAndUnclosedQuotes()
    {
        for (String input : new String[] {"KEY=x\nkey=y", "export KEY=x", "KEY='x", "BAD", "KEY=x\u0000",
            "IGNORED=\"unclosed", "\tKEY=value", "# comment\t", "KEY=x\u0085"})
        {
            assertThrows(IllegalArgumentException.class, () -> EnvFile.parse(input));
        }
    }

    @Test
    void bindsDocumentStorageLiterallyAndOnlySelectsEditionAppropriateProperties()
    {
        Map<String, String> values = Map.of("DOCUKORE_DOCUMENTS_LOCAL_ROOT", "C:\\fictional\\${root}",
            "DOCUKORE_DOCUMENTS_SCRATCH_ROOT", "C:\\fictional\\scratch",
            "DOCUKORE_DOCUMENTS_S3_BUCKET", "fictional-private-bucket",
            "DOCUKORE_DOCUMENTS_S3_ENDPOINT", "https://objects.example.invalid",
            "DOCUKORE_DOCUMENTS_S3_REGION", "eu-west-3", "DOCUKORE_DOCUMENTS_S3_PREFIX", "originals",
            "DOCUKORE_DOCUMENTS_S3_access_key", "fictional-access",
            "DOCUKORE_DOCUMENTS_S3_secret_key", "fictional-secret${docukore.documents.s3.region}");
        var local = ApplicationEnvironment.resolve(values, new String[0], "local", null).environment();
        assertEquals("C:\\fictional\\${root}", local.getProperty("docukore.documents.local.root"));
        assertNull(local.getProperty("docukore.documents.s3.bucket"));
        assertNull(local.getProperty("docukore.documents.s3.endpoint"));
        assertNull(local.getProperty("docukore.documents.s3.access-key"));
        assertNull(local.getProperty("docukore.documents.s3.secret-key"));
        var hosted = ApplicationEnvironment.resolve(values, new String[0], "hosted", null).environment();
        assertEquals("fictional-private-bucket", hosted.getProperty("docukore.documents.s3.bucket"));
        assertEquals("eu-west-3", hosted.getProperty("docukore.documents.s3.region"));
        assertEquals("originals", hosted.getProperty("docukore.documents.s3.prefix"));
        var s3 = Binder.get(hosted).bind("docukore.documents.s3", DocumentStorageProperties.S3.class).get();
        assertTrue("fictional-access".equals(s3.accessKey()));
        assertTrue("fictional-secret${docukore.documents.s3.region}".equals(s3.secretKey()));
        assertNull(hosted.getProperty("docukore.documents.local.root"));
    }

    @Test
    void selectsHostedConnectionOverridesOnlyInHostedMode()
    {
        Map<String, String> values = Map.of("DB_URL", "local", "DOCUKORE_HOSTED_DB_URL", "hosted",
            "SPRING_PROFILES_ACTIVE", "local", "DOCUKORE_BOOTSTRAP_PASSWORD", "private-admin",
            "DOCUKORE_TEST_PASSWORD", "private-test");
        ApplicationEnvironment.Prepared local = ApplicationEnvironment.resolve(values, new String[0], null, null);
        assertEquals("local", local.values().get("DB_URL"));
        ApplicationEnvironment.Prepared hosted = ApplicationEnvironment.resolve(values,
            new String[] {"--spring.profiles.active=hosted"}, null, null);
        assertEquals("hosted", hosted.values().get("DB_URL"));
        assertNull(hosted.environment().getProperty("DOCUKORE_BOOTSTRAP_PASSWORD"));
        assertNull(hosted.environment().getProperty("DOCUKORE_TEST_PASSWORD"));
        assertThrows(IllegalArgumentException.class, () -> ApplicationEnvironment.resolve(values,
            new String[] {"--spring.profiles.active=local,hosted"}, null, null));
    }

    @Test
    void fictionalDataConsoleRequiresAnExplicitLocalDevelopmentLaunch()
    {
        String option = "--docukore.diagnostics.fictional-data=true";
        String key = "docukore.diagnostics.fictional-data";
        assertNull(ApplicationEnvironment.resolve(Map.of(), new String[0], "local", null).environment()
            .getProperty(key));
        assertEquals("true", ApplicationEnvironment.resolve(Map.of(), new String[]{option}, "local", null)
            .environment().getProperty(key));
        assertThrows(IllegalArgumentException.class,
            () -> ApplicationEnvironment.resolve(Map.of(), new String[]{option}, "hosted", null));
    }

    @Test
    void composeTransportOverridesHostedUrlsWithoutDuplicatingCredentials()
    {
        Map<String, String> values = Map.of("DB_URL", "host-url", "DB_PASSWORD", "fictional",
            "DOCUKORE_COMPOSE_DB_URL", "compose-url");
        ApplicationEnvironment.Prepared host = ApplicationEnvironment.resolve(values,
            new String[] {"--spring.profiles.active=hosted"}, null, null);
        assertEquals("host-url", host.values().get("DB_URL"));
        ApplicationEnvironment.Prepared compose = ApplicationEnvironment.resolve(values,
            new String[] {"--spring.profiles.active=hosted", "--docukore.env.context=compose"}, null, null);
        assertEquals("compose-url", compose.values().get("DB_URL"));
        assertEquals("fictional", compose.values().get("DB_PASSWORD"));
        assertThrows(IllegalArgumentException.class, () -> ApplicationEnvironment.resolve(values,
            new String[] {"--spring.profiles.active=local", "--docukore.env.context=compose"}, null, null));
    }

    @Test
    void bindsCredentialsLiterallyEvenWhenSpringCouldResolveThePlaceholder()
    {
        String literal = "fictional${user.home}\\#=$\\${user.home}\\\\${user.home}";
        ApplicationEnvironment.Prepared prepared = ApplicationEnvironment.resolve(Map.of("DB_PASSWORD", literal),
            new String[0], null, null);
        prepared.environment().getPropertySources().addLast(new org.springframework.core.env.MapPropertySource(
            "synthetic", Map.of("user.home", "must-not-interpolate")));
        assertEquals(literal, prepared.environment().getProperty("spring.datasource.password"));
        assertEquals(literal,
            Binder.get(prepared.environment()).bind("spring.datasource.password", String.class).get());
    }

    @Test
    void bindsPlatformSchemaFromEnvWhenPresentAndResolvesDefaultPublicWhenAbsentOrBlank()
    {
        var omitted = ApplicationEnvironment.resolve(Map.of(), new String[0], "local", null);
        assertNull(omitted.environment().getProperty("docukore.platform.schema"));
        assertEquals("public", Binder.get(omitted.environment())
            .bind("docukore.platform", PlatformProperties.class)
            .orElseGet(() -> new PlatformProperties(null))
            .schema());

        var blank = ApplicationEnvironment.resolve(Map.of("DOCUKORE_PLATFORM_SCHEMA", "   "),
            new String[0], "local", null);
        assertNull(blank.environment().getProperty("docukore.platform.schema"));
        assertEquals("public", new PlatformProperties(null).schema());

        var custom = ApplicationEnvironment.resolve(Map.of("DOCUKORE_PLATFORM_SCHEMA", "docukore_platform"),
            new String[0], "local", null);
        assertEquals("docukore_platform", custom.values().get("DOCUKORE_PLATFORM_SCHEMA"));
        assertEquals("docukore_platform", custom.environment().getProperty("docukore.platform.schema"));
        assertEquals("docukore_platform", Binder.get(custom.environment())
            .bind("docukore.platform", PlatformProperties.class).get().schema());

        assertThrows(IllegalArgumentException.class, () -> new PlatformProperties("pg_catalog"));
        assertThrows(IllegalArgumentException.class, () -> new PlatformProperties("information_schema"));
        assertThrows(IllegalArgumentException.class, () -> new PlatformProperties("Public"));
    }

    @Test
    void explicitAbsoluteInstalledFileDoesNotDependOnWorkingDirectory() throws Exception
    {
        Path directory = Files.createTempDirectory(Path.of("target").toAbsolutePath(), "env-location-");
        try
        {
            Path file = Files.writeString(directory.resolve(".env"), "KEY=value\n");
            assertEquals(file, ApplicationEnvironment.locate(file.toString(), directory.resolve("unrelated"), null));
            assertThrows(IllegalArgumentException.class,
                () -> ApplicationEnvironment.locate(directory.resolve("missing").toString(), directory, null));
            assertThrows(IllegalArgumentException.class,
                () -> ApplicationEnvironment.locate(".env", directory, null));
            assertEquals("value", EnvFile.read(file).get("KEY"));
        } finally
        {
            try (var paths = Files.walk(directory))
            {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList())
                {
                    Files.delete(path);
                }
            }
        }
    }
}
