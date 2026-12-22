/**
 * Shared HTTP infrastructure: the single public API error representation, validation envelopes,
 * query-validation exception, cross-cutting MVC exception policy, error-response correlation and
 * JSON security/firewall writers, and the framework {@code /error} controller boundary.
 * Feature-specific advice remains in its owning module.
 */
@org.springframework.modulith.NamedInterface("web")
package com.docukore.infrastructure.web;
