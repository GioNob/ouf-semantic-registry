package it.comune.trieste.ouf.semantic.api;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.Set;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@ConditionalOnProperty(name = {"ouf.semantic.row-model.enabled","ouf.semantic.row-model.remote-enabled",
    "ouf.iam.enabled","ouf.semantic.row-model.v2-enabled","ouf.semantic.row-model.codelist-v1-enabled"}, havingValue = "true")
final class CodelistExchangeFilter extends OncePerRequestFilter {
  private static final String BASE = "/api/internal/v1/semantic/row-model/";
  private static final Set<String> PATHS = Set.of(BASE + "catalog", BASE + "codelist",
      BASE + "codelist/index", BASE + "codelist/artifact");

  @Override protected boolean shouldNotFilter(HttpServletRequest request) {
    return !exchangeRoute(request);
  }

  static boolean exchangeRoute(HttpServletRequest request) {
    return PATHS.contains(request.getRequestURI().substring(request.getContextPath().length()));
  }

  @Override protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws IOException, ServletException {
    res.setHeader("Cache-Control","no-store");
    if (req.getHeader("Idempotency-Key") != null || req.getQueryString() != null) res.setStatus(400);
    else if (req.getHeader("Content-Encoding") != null) res.setStatus(415);
    else chain.doFilter(req,res);
  }
}
