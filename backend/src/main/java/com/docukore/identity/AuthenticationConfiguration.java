package com.docukore.identity;

import com.docukore.infrastructure.configuration.DeploymentProperties;
import com.docukore.infrastructure.web.ApiErrorResponses;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AccountStatusException;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.firewall.CompositeRequestRejectedHandler;
import org.springframework.security.web.firewall.ObservationMarkingRequestRejectedHandler;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.session.web.http.DefaultCookieSerializer;

import java.io.Serial;
import java.time.Clock;
import java.util.Map;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DeploymentProperties.class)
public class AuthenticationConfiguration
{

    @Bean
    Clock applicationClock()
    {
        return Clock.systemUTC();
    }

    @Bean
    PasswordEncoder passwordEncoder()
    {
        return new DelegatingPasswordEncoder("bcrypt", Map.of("bcrypt", new BCryptPasswordEncoder(12)));
    }

    @Bean
    DaoAuthenticationProvider accountAuthenticationProvider(AccountRepository accounts, DeploymentProperties deployment,
            PasswordEncoder passwords)
    {
        UserDetailsService users = username ->
        {
            var account = accounts.find(username)
                    .orElseThrow(() -> new UsernameNotFoundException("Authentication failed"));
            if (!deployment.local() && account.pendingEmailVerification())
            {
                return new PendingVerificationUser(account);
            }
            return User.withUsername(account.username())
                    .password(account.passwordHash())
                    .authorities("ACCOUNT")
                    .disabled(!account.loginAllowed(deployment))
                    .build();
        };
        return new VerificationAwareAuthenticationProvider(users, passwords);
    }

    @Bean
    DefaultCookieSerializer sessionCookieSerializer(DeploymentProperties deployment)
    {
        var cookie = new DefaultCookieSerializer();
        cookie.setCookieName("SESSION");
        cookie.setCookiePath("/");
        cookie.setUseHttpOnlyCookie(true);
        cookie.setUseSecureCookie(!deployment.local());
        cookie.setSameSite("Lax");
        return cookie;
    }

    @Bean
    RequestRejectedHandler apiFirewallRejections(ApiErrorResponses responses,
        ObjectProvider<ObservationRegistry> registries)
    {
        var registry = registries.getIfUnique(() -> ObservationRegistry.NOOP);
        return new CompositeRequestRejectedHandler(new ObservationMarkingRequestRejectedHandler(registry),
            responses.firewallRejections());
    }

    @Bean
    SecurityFilterChain authenticationSecurity(HttpSecurity http, AccountRepository accounts,
            DeploymentProperties deployment, AuthenticationErrors publicErrors) throws Exception
    {
        var csrf = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrf.setCookieCustomizer(cookie -> cookie.path("/").sameSite("Lax").secure(!deployment.local()));
        http.authorizeHttpRequests(access -> access
                .requestMatchers(
                    "/api/auth/setup",
                    "/api/auth/signup",
                    "/api/auth/verify-email",
                    "/api/auth/resend-verification",
                    "/api/auth/csrf",
                    "/api/auth/login",
                    "/api/auth/logout",
                    "/actuator/health",
                    "/error")
                .permitAll()
                .anyRequest().authenticated())
            .csrf(config -> config.spa().csrfTokenRepository(csrf))
            .requestCache(cache -> cache.disable())
            .sessionManagement(session -> session.sessionFixation(fixation -> fixation.changeSessionId()))
            .exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, error) ->
                    publicErrors.unauthenticated(request, response, error))
                .accessDeniedHandler((request, response, error) ->
                    publicErrors.forbidden(request, response, error)))
            .formLogin(login -> login.loginProcessingUrl("/api/auth/login")
                .successHandler((request, response, authentication) ->
                {
                    accounts.recordLogin(authentication.getName());
                    response.setStatus(200);
                    response.setContentType("application/json");
                    response.getWriter().write("{\"authenticated\":true}");
                })
                .failureHandler((request, response, error) ->
                {
                    if (error instanceof EmailNotVerifiedException)
                    {
                        publicErrors.emailNotVerified(request, response, error);
                    } else
                    {
                        publicErrors.unauthenticated(request, response, error);
                    }
                }))
            .logout(logout -> logout.logoutUrl("/api/auth/logout")
                .invalidateHttpSession(true)
                .clearAuthentication(true)
                .logoutSuccessHandler((request, response, authentication) ->
                    response.setStatus(204)))
            .addFilterBefore(new AccountSessionFilter(accounts, deployment, publicErrors), AuthorizationFilter.class);
        return http.build();
    }

    private static final class VerificationAwareAuthenticationProvider extends DaoAuthenticationProvider
    {
        VerificationAwareAuthenticationProvider(UserDetailsService users, PasswordEncoder passwords)
        {
            super(users);
            setPasswordEncoder(passwords);
            var preChecks = getPreAuthenticationChecks();
            var postChecks = getPostAuthenticationChecks();
            // Keep pending accounts disabled; reject them only after the password check.
            setPreAuthenticationChecks(user ->
            {
                if (!(user instanceof PendingVerificationUser))
                {
                    preChecks.check(user);
                }
            });
            setPostAuthenticationChecks(user ->
            {
                postChecks.check(user);
                if (user instanceof PendingVerificationUser)
                {
                    throw new EmailNotVerifiedException();
                }
            });
        }
    }

    private static final class PendingVerificationUser extends User
    {
        @Serial
        private static final long serialVersionUID = 1L;

        PendingVerificationUser(AccountRepository.Account account)
        {
            super(account.username(), account.passwordHash(), false, true, true, true,
                AuthorityUtils.NO_AUTHORITIES);
        }
    }

    private static final class EmailNotVerifiedException extends AccountStatusException
    {
        @Serial
        private static final long serialVersionUID = 1L;

        EmailNotVerifiedException()
        {
            super("Email verification required");
        }
    }
}