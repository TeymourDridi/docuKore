/**
 * Cross-cutting diagnostic infrastructure: outer servlet request correlation and MDC lifecycle,
 * dedicated private diagnostic routing and credential scrubbing, safe throwable projection, and
 * gated local/test fictional-data developer failure details, separate from immutable business
 * audit history.
 */
@org.springframework.modulith.NamedInterface("diagnostics")
package com.docukore.infrastructure.diagnostics;
