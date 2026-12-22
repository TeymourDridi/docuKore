/**
 * Cabinet membership entities, explicit permission grants and platform-schema persistence.
 *
 * <p>Exposes its full unnamed API to {@code cabinet.access} for membership and permission
 * governance, and exposes the narrow {@code role-lookup} named interface
 * ({@link com.docukore.cabinet.membership.MembershipRoleLookup}) for trusted server-side role
 * attribution in {@code audit} and {@code cabinet.patient}.
 */
@org.springframework.modulith.ApplicationModule(
    displayName = "Cabinet Membership",
    allowedDependencies = {
        "tenant",
        "infrastructure::configuration"
    }
)
package com.docukore.cabinet.membership;
