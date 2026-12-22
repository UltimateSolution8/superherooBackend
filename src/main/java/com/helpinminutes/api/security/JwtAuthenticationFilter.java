package com.helpinminutes.api.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

public class JwtAuthenticationFilter extends OncePerRequestFilter {
  private final JwtService jwtService;
  private final TokenRevocationCache revocationCache;

  public JwtAuthenticationFilter(JwtService jwtService, TokenRevocationCache revocationCache) {
    this.jwtService = jwtService;
    this.revocationCache = revocationCache;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {

    String auth = request.getHeader(HttpHeaders.AUTHORIZATION);
    if (auth != null && auth.startsWith("Bearer ")) {
      String token = auth.substring("Bearer ".length()).trim();
      try {
        JwtService.ParsedAccessToken parsed = jwtService.parseAccessTokenClaims(token);
        UserPrincipal principal = parsed.principal();
        if (revocationCache == null || !revocationCache.isRevoked(principal.userId(), parsed.issuedAt())) {
          var authorities = List.of(new SimpleGrantedAuthority("ROLE_" + principal.role().name()));
          var authentication = new UsernamePasswordAuthenticationToken(principal, null, authorities);
          SecurityContextHolder.getContext().setAuthentication(authentication);
        }
      } catch (Exception ignored) {
        // Invalid or revoked tokens are treated as unauthenticated.
      }
    }

    filterChain.doFilter(request, response);
  }
}
