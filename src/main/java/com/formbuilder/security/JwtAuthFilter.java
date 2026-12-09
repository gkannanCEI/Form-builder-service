package com.formbuilder.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Reads the <code>Authorization: Bearer &lt;jwt&gt;</code> header and exposes the user as a request
 * attribute. It never rejects a request itself: enforcement happens where the controller declares a
 * {@link CurrentUser} parameter (mandatory) or an <code>Optional&lt;CurrentUser&gt;</code> parameter
 * (optional authentication).
 */
@Component
public class JwtAuthFilter extends OncePerRequestFilter {

    private static final Pattern BEARER = Pattern.compile(Pattern.quote("Bearer "));

    private final JwtService jwtService;

    public JwtAuthFilter(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String header = request.getHeader("Authorization");
        String token = header == null ? null : BEARER.matcher(header).replaceFirst("");
        if (token != null && !token.isEmpty()) {
            Optional<CurrentUser> user = jwtService.authenticate(token);
            if (user.isPresent()) {
                request.setAttribute(CurrentUser.REQUEST_ATTRIBUTE, user.get());
            } else {
                request.setAttribute(CurrentUser.INVALID_TOKEN_ATTRIBUTE, Boolean.TRUE);
            }
        }
        chain.doFilter(request, response);
    }
}
