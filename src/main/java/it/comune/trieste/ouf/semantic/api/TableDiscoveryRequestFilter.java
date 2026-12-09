package it.comune.trieste.ouf.semantic.api;

import static it.comune.trieste.ouf.semantic.api.SemanticDiscoveryDelegation.MAX_BODY_BYTES;
import static it.comune.trieste.ouf.semantic.api.TableDiscoveryApi.*;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public final class TableDiscoveryRequestFilter extends OncePerRequestFilter {
  static final String BODY = "ouf.semantic.tableDiscoveryBody";
  private static final PathPattern ROW_CLASSES_ROUTE = PathPatternParser.defaultInstance.parse(BASE_PATH + ROW_CLASSES_PATH);
  private static final PathPattern ASSESS_ROUTE = PathPatternParser.defaultInstance.parse(BASE_PATH + ASSESS_PATH);

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    if (!"POST".equals(request.getMethod())) return true;
    var path = ServletRequestPathUtils.parseAndCache(request).pathWithinApplication();
    return !ROW_CLASSES_ROUTE.matches(path) && !ASSESS_ROUTE.matches(path);
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws IOException, ServletException {
    if (!isJson(request.getContentType())) {
      reject(response, 415, "SEM_DISCOVERY_UNSUPPORTED_MEDIA_TYPE");
      return;
    }
    if (request.getContentLengthLong() > MAX_BODY_BYTES) {
      reject(response, 413, "SEM_DISCOVERY_BODY_TOO_LARGE");
      return;
    }
    byte[] raw = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
    if (raw.length > MAX_BODY_BYTES) {
      reject(response, 413, "SEM_DISCOVERY_BODY_TOO_LARGE");
      return;
    }
    request.setAttribute(BODY, raw);
    chain.doFilter(request, response);
  }

  private static boolean isJson(String contentType) {
    if (contentType == null) return false;
    try {
      return MediaType.APPLICATION_JSON.includes(MediaType.parseMediaType(contentType));
    } catch (InvalidMediaTypeException invalid) {
      return false;
    }
  }

  private static void reject(HttpServletResponse response, int status, String code) throws IOException {
    response.setStatus(status);
    response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    response.getWriter().write("{\"code\":\"" + code + "\"}");
  }
}
