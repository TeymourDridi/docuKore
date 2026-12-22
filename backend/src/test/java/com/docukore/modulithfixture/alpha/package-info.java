/** Fixture module allowed to depend on {@code beta} only. */
@org.springframework.modulith.ApplicationModule(
    displayName = "Fixture Alpha",
    allowedDependencies = {"beta"}
)
package com.docukore.modulithfixture.alpha;
