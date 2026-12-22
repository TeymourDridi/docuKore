package com.docukore.identity;

import com.docukore.infrastructure.configuration.DeploymentProperties;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public final class CurrentAccount
{

    /** Account repository for lookups. */
    private final AccountRepository accounts;

    /** Deployment configuration (local vs hosted). */
    private final DeploymentProperties deployment;

    public CurrentAccount(AccountRepository accounts, DeploymentProperties deployment)
    {
        this.accounts = accounts;
        this.deployment = deployment;
    }

    public UUID requireId()
    {
        return requireAccount().id();
    }

    public Profile requireProfile()
    {
        var account = requireAccount();
        return new Profile(account.id(), account.fullName());
    }

    private AccountRepository.Account requireAccount()
    {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || !(authentication.getPrincipal() instanceof UserDetails principal)
                || principal.getUsername() == null || principal.getUsername().isBlank())
        {
            throw new AuthenticationCredentialsNotFoundException("Authentication is required");
        }
        return accounts.find(principal.getUsername())
                .filter(account -> account.loginAllowed(deployment))
                .orElseThrow(() -> new AuthenticationCredentialsNotFoundException("Authentication is required"));
    }

    /**
     * Identifies the current account and provides its configured display name without exposing credentials.
     *
     * @param id authenticated account identifier
     * @param fullName configured display name, if present
     */
    public record Profile(UUID id, String fullName)
    {
        @Override
        public String toString()
        {
            return "Profile[redacted]";
        }
    }
}