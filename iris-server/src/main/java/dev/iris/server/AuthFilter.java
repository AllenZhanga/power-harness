package dev.iris.server;

import dev.iris.api.*;
import dev.iris.identity.*;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
public class AuthFilter extends OncePerRequestFilter {
  private final AuthService auth;

  public AuthFilter(AuthService auth) {
    this.auth = auth;
  }

  private static final String PRINCIPAL = AuthFilter.class.getName() + ".principal";

  @Override
  protected boolean shouldNotFilterAsyncDispatch() {
    return false;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    // MVC dispatches again on completion of an SSE stream. Restore this request's
    // authenticated identity for ResourceGate without touching the committed response.
    if (isAsyncDispatch(req) && req.getAttribute(PRINCIPAL) instanceof Identity saved) {
      try (var binding = Identity.bind(saved)) {
        chain.doFilter(req, res);
      }
      return;
    }
    String trace = Json.id("req");
    req.setAttribute("trace_id", trace);
    res.setHeader("X-Request-Id", trace);
    res.setHeader("X-Content-Type-Options", "nosniff");
    res.setHeader("X-Frame-Options", "DENY");
    res.setHeader("Referrer-Policy", "same-origin");
    try {
      String path = req.getRequestURI();
      boolean admin = path.startsWith("/admin/v1/");
      boolean login = path.equals("/admin/v1/auth/login");
      Identity principal = null;
      if (path.startsWith("/api/v1/")) {
        Access access = auth.api(req.getHeader("Authorization"));
        principal = auth.directory.app(access);
        req.setAttribute("access", access);
      } else if (login) auth.checkOrigin(req);
      else if (admin && !path.startsWith("/admin/v1/auth/oidc/")) {
        var session = auth.session(req);
        if (!Set.of("GET", "HEAD", "OPTIONS").contains(req.getMethod())) {
          auth.checkOrigin(req);
          if (!Json.equalSecret(
              session.path("csrf").asText(),
              req.getHeader("X-CSRF-Token") == null ? "" : req.getHeader("X-CSRF-Token")))
            throw new Failure(403, "CSRF_REQUIRED", "管理请求需要 CSRF 令牌");
        }
        principal = auth.directory.resolve(session);
        auth.directory.tenant(principal.tenant());
      }
      if (principal == null) {
        chain.doFilter(req, res);
        return;
      }
      req.setAttribute(PRINCIPAL, principal);
      try (var binding = Identity.bind(principal)) {
        if (admin) req.setAttribute("access", auth.console(null));
        chain.doFilter(req, res);
      }
    } catch (Failure e) {
      res.setStatus(e.status());
      res.setContentType("application/json;charset=UTF-8");
      res.getWriter()
          .write(
              Json.obj(
                      "error",
                      Json.obj("code", e.code(), "message", e.getMessage(), "trace_id", trace))
                  .toString());
    }
  }
}
