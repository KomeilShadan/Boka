package dev.komeil.boka.config;

import jakarta.servlet.DispatcherType;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Profile("!production")
@EnableMethodSecurity
public class SecurityConfig {
  @Bean
  PasswordEncoder passwordEncoder() {
    return new BCryptPasswordEncoder(12);
  }

  @Bean
  SecurityFilterChain apiSecurity(
      HttpSecurity http, SecurityProblems problems, Environment environment) throws Exception {
    return http.csrf(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .requestCache(AbstractHttpConfigurer::disable)
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .httpBasic(basic -> basic.authenticationEntryPoint(problems))
        .exceptionHandling(
            errors -> errors.authenticationEntryPoint(problems).accessDeniedHandler(problems))
        .authorizeHttpRequests(
            auth -> {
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
                      HttpMethod.POST, "/api/v1/providers", "/api/v1/providers/{providerId}/slots")
                  .hasRole("ADMIN")
                  .requestMatchers(HttpMethod.GET, "/api/v1/providers/{providerId}/slots")
                  .authenticated();
              if (environment.matchesProfiles("local", "demo")) {
                auth.requestMatchers(
                        HttpMethod.GET,
                        "/v3/api-docs",
                        "/v3/api-docs/**",
                        "/swagger-ui.html",
                        "/swagger-ui/**")
                    .permitAll();
                auth.requestMatchers(
                        HttpMethod.POST, "/api/v1/reservations", "/api/v1/reservations/{id}/cancel")
                    .hasRole("CUSTOMER")
                    .requestMatchers(
                        HttpMethod.GET, "/api/v1/reservations/{id}", "/api/v1/me/reservations")
                    .hasRole("CUSTOMER");
              }
              auth.anyRequest().denyAll();
            })
        .build();
  }
}
