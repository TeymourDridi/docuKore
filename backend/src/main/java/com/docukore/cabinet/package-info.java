/**
 * Medical-cabinet business capabilities namespace.
 *
 * <p>This package is a pure grouping namespace with no classes of its own. Under the configured
 * {@code explicitly-annotated} Spring Modulith detection strategy, each cabinet capability
 * ({@code cabinet.membership}, {@code cabinet.access}, {@code cabinet.patient},
 * {@code cabinet.consultation}, {@code cabinet.appointment}, {@code cabinet.prescription}) is
 * discovered as an independent top-level application module rather than a private sub-module of an
 * empty parent.
 */
package com.docukore.cabinet;
