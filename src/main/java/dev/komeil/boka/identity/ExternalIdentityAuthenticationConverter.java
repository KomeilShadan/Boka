package dev.komeil.boka.identity;

import java.util.List;
import org.springframework.context.annotation.Profile;
import org.springframework.core.convert.converter.Converter;
import org.springframework.dao.DataAccessException;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;

@Component
@Profile("production")
public class ExternalIdentityAuthenticationConverter
    implements Converter<Jwt, AbstractAuthenticationToken> {
  private final UserRepository users;
  private final RequestLimitService limits;

  public ExternalIdentityAuthenticationConverter(UserRepository users, RequestLimitService limits) {
    this.users = users;
    this.limits = limits;
  }

  @Override
  public AbstractAuthenticationToken convert(Jwt jwt) {
    if (jwt.getSubject() == null || jwt.getSubject().isBlank()) {
      throw new BadCredentialsException("An external subject is required");
    }
    AppUser user;
    try {
      user =
          users
              .findByExternalIdentity(jwt.getIssuer().toString(), jwt.getSubject())
              .filter(AppUser::isEnabled)
              .orElseThrow(() -> new BadCredentialsException("External identity is not enabled"));
    } catch (DataAccessException | CannotCreateTransactionException failure) {
      throw new InternalAuthenticationServiceException("Account lookup unavailable", failure);
    }
    try {
      if (!limits.allow("account", user.getId().toString(), 120)) throw new RequestLimitException();
    } catch (DataAccessException | CannotCreateTransactionException failure) {
      throw new InternalAuthenticationServiceException(
          "Account request limits unavailable", failure);
    }
    return new JwtAuthenticationToken(
        jwt,
        List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name())),
        user.getUsername());
  }
}
