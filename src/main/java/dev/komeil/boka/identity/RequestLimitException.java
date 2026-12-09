package dev.komeil.boka.identity;

import org.springframework.security.core.AuthenticationException;

public class RequestLimitException extends AuthenticationException {
  public RequestLimitException() {
    super("Request limit exceeded");
  }
}
