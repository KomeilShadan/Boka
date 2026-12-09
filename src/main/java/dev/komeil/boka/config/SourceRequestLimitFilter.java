package dev.komeil.boka.config;

import dev.komeil.boka.identity.RequestLimitException;
import dev.komeil.boka.identity.RequestLimitService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

class SourceRequestLimitFilter extends OncePerRequestFilter {
  private static final int MAX_BODY_BYTES = 65536;
  private final RequestLimitService limits;
  private final SecurityProblems problems;

  SourceRequestLimitFilter(RequestLimitService limits, SecurityProblems problems) {
    this.limits = limits;
    this.problems = problems;
  }

  @Override
  protected boolean shouldNotFilter(HttpServletRequest request) {
    return !request.getRequestURI().startsWith("/api/");
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    try {
      if (!limits.allow("source", request.getRemoteAddr(), 120)) {
        problems.commenceBearer(request, response, new RequestLimitException());
        return;
      }
    } catch (DataAccessException | CannotCreateTransactionException failure) {
      problems.commenceBearer(
          request,
          response,
          new InternalAuthenticationServiceException("Request limits unavailable", failure));
      return;
    }
    if (request.getContentLengthLong() > MAX_BODY_BYTES) {
      problems.write(
          request, response, HttpStatus.PAYLOAD_TOO_LARGE, "Request body exceeds 65536 bytes");
      return;
    }
    byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
    if (body.length > MAX_BODY_BYTES) {
      problems.write(
          request, response, HttpStatus.PAYLOAD_TOO_LARGE, "Request body exceeds 65536 bytes");
      return;
    }
    chain.doFilter(new BufferedRequest(request, body), response);
  }

  private static final class BufferedRequest extends HttpServletRequestWrapper {
    private final byte[] body;

    BufferedRequest(HttpServletRequest request, byte[] body) {
      super(request);
      this.body = body;
    }

    @Override
    public ServletInputStream getInputStream() {
      var source = new ByteArrayInputStream(body);
      return new ServletInputStream() {
        @Override
        public int read() {
          return source.read();
        }

        @Override
        public boolean isFinished() {
          return source.available() == 0;
        }

        @Override
        public boolean isReady() {
          return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
          throw new UnsupportedOperationException("Request body uses synchronous MVC reads");
        }
      };
    }

    @Override
    public BufferedReader getReader() {
      return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }
  }
}
