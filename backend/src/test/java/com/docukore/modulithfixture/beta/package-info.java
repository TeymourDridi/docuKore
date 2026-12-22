/** Fixture module permitting zero outgoing dependencies; its code intentionally violates this rule. */
@org.springframework.modulith.ApplicationModule(
    displayName = "Fixture Beta",
    allowedDependencies = {}
)
package com.docukore.modulithfixture.beta;
