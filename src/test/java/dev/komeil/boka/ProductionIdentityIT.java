package dev.komeil.boka;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@ActiveProfiles(value = "production", inheritProfiles = false)
class ProductionIdentityIT extends ApiIntegrationTest {
  @Autowired DataSource database;
  private static final String ISSUER = "https://identity.example.test/realms/boka";
  private static final RSAKey KEY;
  private static final HttpServer KEYS;

  static {
    try {
      KEY = new RSAKeyGenerator(2048).keyID("test-key").generate();
      KEYS = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      KEYS.createContext(
          "/jwks",
          exchange -> {
            byte[] body =
                new JWKSet(KEY.toPublicJWK())
                    .toString()
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var stream = exchange.getResponseBody()) {
              stream.write(body);
            }
          });
      KEYS.start();
    } catch (Exception failure) {
      throw new ExceptionInInitializerError(failure);
    }
  }

  @DynamicPropertySource
  static void identitySettings(DynamicPropertyRegistry registry) {
    registry.add("boka.security.issuer", () -> ISSUER);
    registry.add("boka.security.audience", () -> "boka-api");
    registry.add(
        "boka.security.jwk-set-uri",
        () -> "http://127.0.0.1:" + KEYS.getAddress().getPort() + "/jwks");
  }

  @AfterAll
  static void stopKeys() {
    KEYS.stop(0);
  }

  @BeforeEach
  void identity() {
    jdbc.update("DELETE FROM request_limits");
    jdbc.update("DELETE FROM external_identities");
    jdbc.update("DELETE FROM users");
    var id = UUID.randomUUID();
    jdbc.update(
        """
        INSERT INTO users VALUES (?, 'oidc-customer', 'external-login-only', 'CUSTOMER', true, clock_timestamp())
        """,
        id);
    jdbc.update("INSERT INTO external_identities VALUES (?, 'subject-1', ?)", ISSUER, id);
  }

  @Test
  void validatesRealSignaturesIssuerAudienceAndLifetime() throws Exception {
    assertThat(
            bearer(token(ISSUER, "boka-api", "subject-1", Instant.now().plusSeconds(120)))
                .statusCode())
        .isEqualTo(200);
    assertThat(
            bearer(
                    token(
                        "https://wrong.example",
                        "boka-api",
                        "subject-1",
                        Instant.now().plusSeconds(120)))
                .statusCode())
        .isEqualTo(401);
    assertThat(
            bearer(token(ISSUER, "wrong-audience", "subject-1", Instant.now().plusSeconds(120)))
                .statusCode())
        .isEqualTo(401);
    assertThat(
            bearer(token(ISSUER, "boka-api", "subject-1", Instant.now().minusSeconds(120)))
                .statusCode())
        .isEqualTo(401);
    assertThat(bearer("invalid-token").statusCode()).isEqualTo(401);
    var invalid = bearer("invalid-token");
    assertThat(invalid.headers().firstValue("WWW-Authenticate")).hasValue("Bearer");
    assertThat(invalid.headers().firstValue("Content-Type")).hasValue("application/problem+json");
    assertThat(json(invalid).get("status").asInt()).isEqualTo(401);
    assertThat(bearer(token(ISSUER, "boka-api", "subject-1", null)).statusCode()).isEqualTo(401);
    var foreignKey = new RSAKeyGenerator(2048).keyID(KEY.getKeyID()).generate();
    var valid =
        SignedJWT.parse(token(ISSUER, "boka-api", "subject-1", Instant.now().plusSeconds(120)));
    var forged = new SignedJWT(valid.getHeader(), valid.getJWTClaimsSet());
    forged.sign(new RSASSASigner(foreignKey));
    assertThat(bearer(forged.serialize()).statusCode()).isEqualTo(401);
  }

  @Test
  void rejectsOversizeDeclaredAndChunkedBodies() throws Exception {
    String body = "x".repeat(65537);
    var declared = request(port, "POST", "/api/v1/reservations", null, null, body);
    assertThat(declared.statusCode()).isEqualTo(413);
    var uri = java.net.URI.create("http://127.0.0.1:" + port + "/api/v1/reservations");
    try (var client = java.net.http.HttpClient.newHttpClient()) {
      var chunked =
          java.net.http.HttpRequest.newBuilder(uri)
              .timeout(java.time.Duration.ofSeconds(10))
              .header("Content-Type", "application/json")
              .POST(
                  java.net.http.HttpRequest.BodyPublishers.ofInputStream(
                      () ->
                          new java.io.ByteArrayInputStream(
                              body.getBytes(java.nio.charset.StandardCharsets.UTF_8))))
              .build();
      var response = client.send(chunked, java.net.http.HttpResponse.BodyHandlers.ofString());
      assertThat(response.statusCode()).isEqualTo(413);
      assertThat(response.body()).contains("Request body exceeds 65536 bytes");
    }
  }

  @Test
  void sourceLimitsApplyBeforeAuthenticationAndReturn429() throws Exception {
    assertThat(bearer("invalid-token").statusCode()).isEqualTo(401);
    jdbc.update("UPDATE request_limits SET hits = 120 WHERE scope = 'source'");
    var blocked = bearer("invalid-token");
    assertThat(blocked.statusCode()).isEqualTo(429);
    assertThat(blocked.headers().firstValue("Retry-After")).hasValue("60");
    assertThat(json(blocked).get("status").asInt()).isEqualTo(429);
  }

  @Test
  void databaseLookupTimeoutReturns503AndRecovers() throws Exception {
    var token = token(ISSUER, "boka-api", "subject-1", Instant.now().plusSeconds(120));
    try (var connection = database.getConnection();
        var statement = connection.createStatement()) {
      connection.setAutoCommit(false);
      try {
        statement.execute("LOCK TABLE users IN ACCESS EXCLUSIVE MODE");
        var response = bearer(token);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
        assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
        assertThat(json(response).get("detail").asString())
            .isEqualTo("Authentication service is unavailable");
      } finally {
        connection.rollback();
      }
    }
    assertThat(bearer(token).statusCode()).isEqualTo(200);
  }

  @Test
  void mapsSubjectToLocalAccountAndChecksDisabledStateAndLocalRoles() throws Exception {
    var token = token(ISSUER, "boka-api", "subject-1", Instant.now().plusSeconds(120));
    var response =
        request(
            port,
            "GET",
            "/api/v1/me/reservations",
            null,
            null,
            null,
            "Authorization",
            "Bearer " + token);
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    var forbidden =
        request(
            port,
            "POST",
            "/api/v1/providers",
            null,
            null,
            mapper.writeValueAsString(Map.of("displayName", "Denied")),
            "Authorization",
            "Bearer " + token);
    assertThat(forbidden.statusCode()).isEqualTo(403);
    assertThat(forbidden.headers().firstValue("Content-Type")).hasValue("application/problem+json");
    assertThat(json(forbidden).get("status").asInt()).isEqualTo(403);
    jdbc.update("UPDATE users SET enabled = false");
    assertThat(bearer(token).statusCode()).isEqualTo(401);
    jdbc.update("UPDATE users SET enabled = true");
    assertThat(
            bearer(token(ISSUER, "boka-api", "unmapped-subject", Instant.now().plusSeconds(120)))
                .statusCode())
        .isEqualTo(401);
    assertThat(get(port, "/api/v1/status", "oidc-customer", "external-login-only").statusCode())
        .isEqualTo(401);
    assertThat(get(port, "/v3/api-docs").statusCode()).isEqualTo(401);
  }

  private java.net.http.HttpResponse<String> bearer(String token) throws Exception {
    return request(
        port, "GET", "/api/v1/status", null, null, null, "Authorization", "Bearer " + token);
  }

  private String token(String issuer, String audience, String subject, Instant expiry)
      throws Exception {
    var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256)
                .type(JOSEObjectType.JWT)
                .keyID(KEY.getKeyID())
                .build(),
            new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject(subject)
                .issueTime(Date.from(Instant.now().minusSeconds(180)))
                .expirationTime(expiry == null ? null : Date.from(expiry))
                .claim("roles", java.util.List.of("ADMIN"))
                .build());
    jwt.sign(new RSASSASigner(KEY));
    return jwt.serialize();
  }
}
