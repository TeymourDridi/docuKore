package com.docukore.support;

import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.mock.env.MockEnvironment;

/** Non-Spring unit tests otherwise receive SLF4J's bare root logger, not the application's real routing. */
public final class ApplicationLoggingExtension implements BeforeAllCallback, AfterAllCallback
{
    @Override
    public void beforeAll(ExtensionContext context)
    {
        var environment = new MockEnvironment().withProperty("docukore.diagnostics.directory",
            "target/wp2-unit-diagnostics");
        environment.setActiveProfiles("test");
        var logging = LoggingSystem.get(context.getRequiredTestClass().getClassLoader());
        logging.beforeInitialize();
        logging.initialize(new LoggingInitializationContext(environment), "classpath:logback-spring.xml", null);
    }

    @Override
    public void afterAll(ExtensionContext context)
    {
        LoggingSystem.get(context.getRequiredTestClass().getClassLoader()).cleanUp();
    }
}
