/**
 * Account registration, email verification and initial cabinet onboarding workflow.
 *
 * <p>Declared as a nested module ({@code identity.registration}) so core authentication and actor
 * resolution in {@code identity} remain free of platform provisioning dependencies while signup
 * coordinates {@code identity} and {@code platform::provisioning}.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Identity Registration",
    allowedDependencies = {
        "identity",
        "platform::provisioning",
        "infrastructure::configuration",
        "infrastructure::web"
    }
)
package com.docukore.identity.registration;
