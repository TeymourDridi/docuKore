package com.docukore.cabinet.membership;

import org.springframework.modulith.NamedInterface;

import java.util.Optional;
import java.util.UUID;

/**
 * Narrow cross-module contract for resolving an active cabinet member's trusted server-side role.
 *
 * <p>Used by audit attribution and asynchronous deletion admission without exposing membership
 * persistence details or authorization queries outside {@code cabinet.membership}.</p>
 */
@NamedInterface("role-lookup")
public interface MembershipRoleLookup
{
    /**
     * Resolve only an active member's server-maintained cabinet role.
     *
     * @param cabinetId the active cabinet
     * @param userId the authenticated account
     * @return the trusted role, or empty when access is inactive
     */
    Optional<String> findActiveRole(UUID cabinetId, UUID userId);
}
