package dev.komeil.boka;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class OpenApiIT extends ApiIntegrationTest {
  @Test
  void swaggerUiAndDocumentAreAvailableInDemoProfile() throws Exception {
    assertThat(get(port, "/swagger-ui/index.html").statusCode()).isEqualTo(200);
    var response = get(port, "/v3/api-docs");
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    var spec = json(response);
    assertThat(
            spec.get("components").get("securitySchemes").get("basicAuth").get("scheme").asString())
        .isEqualTo("basic");
    var paths = spec.get("paths");
    var keyPattern =
        paths
            .get("/api/v1/reservations")
            .get("post")
            .get("parameters")
            .get(0)
            .get("schema")
            .get("pattern")
            .asString();
    assertThat(keyPattern).startsWith("^").endsWith("$");
    var uuidPattern =
        spec.get("components")
            .get("schemas")
            .get("CreateHoldRequest")
            .get("properties")
            .get("slotId")
            .get("pattern")
            .asString();
    assertThat(uuidPattern).startsWith("^").endsWith("$").doesNotContain("(?i)");
    assertThat(paths.has("/api/v1/reservations/{id}/confirm")).isFalse();
    assertThat(
            paths.get("/api/v1/reservations/{id}/cancel").get("post").get("responses").has("200"))
        .isTrue();
    assertThat(
            paths
                .get("/api/v1/reservations")
                .get("post")
                .get("responses")
                .get("201")
                .get("content")
                .get("application/json")
                .get("schema")
                .get("$ref")
                .asString())
        .endsWith("/ReservationResponse");
    assertThat(get(port, "/v3/api-docs/swagger-config").statusCode()).isEqualTo(200);
    assertThat(get(port, "/swagger-ui/swagger-ui-bundle.js").statusCode()).isEqualTo(200);
  }

  @Test
  void examplesDriveProviderSlotHoldReadAndCancelFlow() throws Exception {
    var spec = json(get(port, "/v3/api-docs"));
    var schemas = spec.get("components").get("schemas");
    var provider =
        call(
            "POST",
            "/api/v1/providers",
            "admin",
            Map.of(
                "displayName",
                schemas
                    .get("CreateProviderRequest")
                    .get("properties")
                    .get("displayName")
                    .get("example")
                    .asString()));
    assertThat(provider.statusCode()).isEqualTo(201);
    var slotExample = schemas.get("CreateSlotRequest").get("properties");
    var slot =
        call(
            "POST",
            "/api/v1/providers/" + json(provider).get("id").asString() + "/slots",
            "admin",
            Map.of(
                "startsAt",
                slotExample.get("startsAt").get("example").asString(),
                "endsAt",
                slotExample.get("endsAt").get("example").asString()));
    assertThat(slot.statusCode()).as(slot.body()).isEqualTo(201);
    var browse =
        call(
            "GET",
            "/api/v1/providers/"
                + json(provider).get("id").asString()
                + "/slots?from=2030-01-02T00:00:00Z&to=2030-01-03T00:00:00Z",
            "customer1",
            null);
    assertThat(browse.statusCode()).isEqualTo(200);
    assertThat(json(browse).get("items").size()).isEqualTo(1);
    var held =
        call(
            "POST",
            "/api/v1/reservations",
            "customer1",
            Map.of("slotId", json(slot).get("id").asString()),
            "Idempotency-Key",
            "appointment-001");
    assertThat(held.statusCode()).isEqualTo(201);
    var id = json(held).get("id").asString();
    assertThat(call("GET", "/api/v1/reservations/" + id, "customer1", null).statusCode())
        .isEqualTo(200);
    var cancelled =
        call(
            "POST",
            "/api/v1/reservations/" + id + "/cancel",
            "customer1",
            null,
            "Idempotency-Key",
            "appointment-001");
    assertThat(cancelled.statusCode()).as(cancelled.body()).isEqualTo(200);
    assertThat(json(cancelled).get("status").asString()).isEqualTo("CANCELLED");
    var history = call("GET", "/api/v1/me/reservations", "customer1", null);
    assertThat(history.statusCode()).isEqualTo(200);
    assertThat(json(history).get("items").get(0).get("status").asString()).isEqualTo("CANCELLED");
    assertThat(call("GET", "/api/v1/status", "customer1", null).statusCode()).isEqualTo(200);
  }
}
