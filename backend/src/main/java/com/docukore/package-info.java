/**
 * Application entry-point package for the Docukore medical practice management platform.
 *
 * <p>Hosts {@link com.docukore.DocukoreApplication} as the single Spring Boot and Spring Modulith
 * root entry point. Cross-cutting technical capabilities live under {@code com.docukore.infrastructure}
 * rather than in the root package, and feature/platform modules must not depend back on root-package
 * types.
 *
 * @since 1.0.0
 */
package com.docukore;