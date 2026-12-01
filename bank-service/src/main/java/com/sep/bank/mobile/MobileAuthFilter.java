package com.sep.bank.mobile;

import java.io.IOException;
import java.util.List;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Autentifikacija mobilne aplikacije zaglavljem {@code Authorization: Bearer <token>}. Namerno nije Spring
 * bean, da se ne bi registrovao i kao globalni servlet filter - dodaje se samo u lanac Spring Security-ja.
 */
public class MobileAuthFilter extends OncePerRequestFilter {

    public static final String ROLE = "CUSTOMER";

    private final MobileAuthService authService;

    public MobileAuthFilter(MobileAuthService authService) {
        this.authService = authService;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/mobile/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String token = bearer(request);
        if (token != null) {
            authService.authenticate(token).ifPresent(customerId -> SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(customerId, null,
                            List.of(new SimpleGrantedAuthority("ROLE_" + ROLE)))));
        }
        chain.doFilter(request, response);
    }

    public static String bearer(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        return header != null && header.startsWith("Bearer ") ? header.substring(7).trim() : null;
    }
}
