package dev.komeil.boka.config;

import dev.komeil.boka.identity.ExternalIdentityAuthenticationConverter;
import dev.komeil.boka.identity.RequestLimitService;
import jakarta.servlet.DispatcherType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("production")
@EnableMethodSecurity
public class ProductionSecurityConfig {
  public ProductionSecurityConfig(Environment environment) {
    if (environment.matchesProfiles("local", "demo")) {
      throw new IllegalStateException("Production cannot use local or demo profiles");
    }
  }

  @Bean
  PasswordEncoder passwordEncoder() {
    return new BCryptPasswordEncoder(12);
  }

  @Bean
  JwtDecoder jwtDecoder(
      @Value("${boka.security.issuer}") String issuer,
      @Value("${boka.security.audience}") String audience,
      @Value("${boka.security.jwk-set-uri}") String jwkSetUri) {
    if (issuer.isBlank() || audience.isBlank() || jwkSetUri.isBlank()) {
      throw new IllegalArgumentException("Issuer, audience and JWK Set URI are required");
    }
    var decoder = NimbusJwtDecoder.withJwkSetUri(jwkSetUri).build();
    decoder.setJwtValidator(
        new DelegatingOAuth2TokenValidator<>(
            JwtValidators.createDefaultWithIssuer(issuer),
            jwt ->
                jwt.getAudience().contains(audience) && jwt.getExpiresAt() != null
                    ? OAuth2TokenValidatorResult.success()
                    : OAuth2TokenValidatorResult.failure(
                        new OAuth2Error(
                            "invalid_token", "Required audience and expiry are missing", null))));
    return decoder;
  }

  @Bean
  SecurityFilterChain productionSecurity(
      HttpSecurity http,
      ExternalIdentityAuthenticationConverter identities,
      SecurityProblems problems,
      RequestLimitService limits)
      throws Exception {
    return http.csrf(AbstractHttpConfigurer::disable)
        .addFilterBefore(
            new SourceRequestLimitFilter(limits, problems), BearerTokenAuthenticationFilter.class)
        .formLogin(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .requestCache(AbstractHttpConfigurer::disable)
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .exceptionHandling(
            errors ->
                errors
                    .authenticationEntryPoint(problems::commenceBearer)
                    .accessDeniedHandler(problems))
        .oauth2ResourceServer(
            resource ->
                resource
                    .authenticationEntryPoint(problems::commenceBearer)
                    .accessDeniedHandler(problems)
                    .withObjectPostProcessor(
                        new ObjectPostProcessor<BearerTokenAuthenticationFilter>() {
                          @Override
                          public <O extends BearerTokenAuthenticationFilter> O postProcess(
                              O filter) {
                            filter.setAuthenticationFailureHandler(problems::commenceBearer);
                            return filter;
                          }
                        })
                    .jwt(jwt -> jwt.jwtAuthenticationConverter(identities)))
        .authorizeHttpRequests(
            auth ->
                auth.dispatcherTypeMatchers(DispatcherType.ERROR)
                    .permitAll()
                    .requestMatchers(EndpointRequest.to("health"))
                    .permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/v1/payments/webhooks/stripe")
                    .permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/v1/reservations/{id}/checkout")
                    .hasRole("CUSTOMER")
                    .requestMatchers(HttpMethod.GET, "/api/v1/payments/operations/{id}")
                    .hasRole("CUSTOMER")
                    .requestMatchers(HttpMethod.POST, "/api/v1/slots/{id}/prices")
                    .hasRole("ADMIN")
                    .requestMatchers(HttpMethod.GET, "/api/v1/slots/{id}/price")
                    .authenticated()
                    .requestMatchers(HttpMethod.GET, "/api/v1/status")
                    .authenticated()
                    .requestMatchers(
                        HttpMethod.POST,
                        "/api/v1/providers",
                        "/api/v1/providers/{providerId}/slots")
                    .hasRole("ADMIN")
                    .requestMatchers(HttpMethod.GET, "/api/v1/providers/{providerId}/slots")
                    .authenticated()
                    .requestMatchers(
                        HttpMethod.POST, "/api/v1/reservations", "/api/v1/reservations/{id}/cancel")
                    .hasRole("CUSTOMER")
                    .requestMatchers(
                        HttpMethod.GET, "/api/v1/reservations/{id}", "/api/v1/me/reservations")
                    .hasRole("CUSTOMER")
                    .anyRequest()
                    .denyAll())
        .build();
  }
}
