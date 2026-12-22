/**
 * Cross-cutting technical infrastructure for the Docukore modular monolith.
 *
 * <p>Owns installation configuration ({@code configuration}), private operational diagnostics
 * ({@code diagnostics}), shared API error envelopes ({@code web}), pre-startup database bootstrap
 * ({@code bootstrap}), and internal persistence/transaction-template wiring ({@code persistence}).
 *
 * <p>Permits zero dependencies on business or tenant modules. Subpackages annotated with
 * {@code @NamedInterface} form the explicit technical contracts consumed by higher modules, while
 * {@code persistence} remains an internal implementation boundary discovered through Spring
 * component scanning.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Infrastructure",
    allowedDependencies = {}
)
package com.docukore.infrastructure;
