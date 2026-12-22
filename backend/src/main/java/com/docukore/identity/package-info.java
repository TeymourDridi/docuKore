/**
 * Identity and authentication module.
 *
 * <p>Handles platform user accounts, authentication, session resolution and authenticated actor
 * lookup ({@link com.docukore.identity.CurrentAccount}). Separates platform-level identity from
 * cabinet membership and clinical authorization, depending only on {@code infrastructure}
 * configuration and web error contracts. Account registration and onboarding live in the nested
 * {@code identity.registration} module.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Identity",
    allowedDependencies = {
        "infrastructure::configuration",
        "infrastructure::web"
    }
)
package com.docukore.identity;
