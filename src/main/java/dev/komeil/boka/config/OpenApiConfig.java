package dev.komeil.boka.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import java.util.Map;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile({"local", "demo"})
class OpenApiConfig {
  @Bean
  OpenAPI apiDocumentation() {
    return new OpenAPI()
        .info(
            new Info()
                .title("Boka API")
                .version("v1")
                .description(
                    "Local appointment API. Create a provider and slot as admin, then authorize as a customer to hold, read and cancel. Use returned IDs in later requests."))
        .components(
            new Components()
                .addSecuritySchemes(
                    "basicAuth",
                    new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("basic"))
                .addSchemas(
                    "ApiProblem",
                    new Schema<>()
                        .type("object")
                        .addProperty("status", new Schema<>().type("integer").example(409))
                        .addProperty(
                            "detail",
                            new Schema<>().type("string").example("Slot is unavailable"))))
        .addSecurityItem(new SecurityRequirement().addList("basicAuth"));
  }

  @Bean
  OpenApiCustomizer operationContracts() {
    return api ->
        api.getPaths()
            .forEach(
                (path, item) ->
                    item.readOperationsMap()
                        .forEach(
                            (method, operation) -> {
                              operation.setSummary(method + " " + path);
                              if (path.endsWith("/webhooks/stripe")) {
                                operation.setSecurity(java.util.List.of());
                                operation.setDescription(
                                    "Sign the unmodified JSON body with the configured webhook secret. The local provider stub generates valid events.");
                                operation.addParametersItem(
                                    new Parameter()
                                        .in("header")
                                        .name("Stripe-Signature")
                                        .required(true)
                                        .schema(new Schema<>().type("string"))
                                        .example("t=<Unix seconds>,v1=<HMAC-SHA256>"));
                                operation.setRequestBody(
                                    new io.swagger.v3.oas.models.parameters.RequestBody()
                                        .required(true)
                                        .content(
                                            new Content()
                                                .addMediaType(
                                                    "application/json",
                                                    new MediaType()
                                                        .schema(new Schema<>().type("object"))
                                                        .example(
                                                            Map.of(
                                                                "id",
                                                                "evt_example",
                                                                "type",
                                                                "checkout.session.completed",
                                                                "livemode",
                                                                false,
                                                                "api_version",
                                                                "2026-11-18.endive")))));
                              }
                              for (String code :
                                  new String[] {
                                    "400", "401", "403", "404", "409", "429", "500", "503"
                                  }) {
                                if (code.equals("409")
                                    && method != io.swagger.v3.oas.models.PathItem.HttpMethod.POST)
                                  continue;
                                if (code.equals("404")
                                    && (path.endsWith("/status")
                                        || path.equals("/api/v1/providers")
                                        || path.equals("/api/v1/me/reservations"))) continue;
                                operation
                                    .getResponses()
                                    .addApiResponse(
                                        code,
                                        new ApiResponse()
                                            .description(
                                                switch (code) {
                                                  case "400" -> "Invalid input";
                                                  case "401" -> "Credentials required";
                                                  case "403" ->
                                                      "Role or profile does not permit this operation";
                                                  case "404" ->
                                                      "Resource missing or owned by another customer";
                                                  case "409" ->
                                                      "Slot unavailable, state conflict or key reused with another target";
                                                  case "500" -> "Internal operation failure";
                                                  case "429" ->
                                                      "Request or active hold limit exceeded";
                                                  default -> "Database operation unavailable";
                                                })
                                            .content(
                                                new Content()
                                                    .addMediaType(
                                                        "application/problem+json",
                                                        new MediaType()
                                                            .example(
                                                                Map.of(
                                                                    "status",
                                                                    Integer.parseInt(code),
                                                                    "detail",
                                                                    "See the response description"))
                                                            .schema(
                                                                new Schema<>()
                                                                    .$ref(
                                                                        "#/components/schemas/ApiProblem")))));
                              }
                              if (path.equals("/api/v1/reservations")
                                  || path.endsWith("/cancel")
                                  || path.endsWith("/checkout")) {
                                operation.addParametersItem(
                                    new Parameter()
                                        .in("header")
                                        .name("Idempotency-Key")
                                        .required(true)
                                        .description(
                                            "Reuse with the same target to replay the original response.")
                                        .schema(
                                            new Schema<>()
                                                .type("string")
                                                .pattern("^[A-Za-z0-9._:-]{1,128}$")
                                                .minLength(1)
                                                .maxLength(128)
                                                .example("appointment-001")));
                              }
                              if (method == io.swagger.v3.oas.models.PathItem.HttpMethod.POST
                                  && (path.equals("/api/v1/reservations")
                                      || path.endsWith("/cancel"))) {
                                operation.getResponses().remove("200");
                                operation
                                    .getResponses()
                                    .addApiResponse(
                                        path.endsWith("/cancel") ? "200" : "201",
                                        new ApiResponse()
                                            .description(
                                                "Committed result. Identical retries replay the original JSON.")
                                            .content(
                                                new Content()
                                                    .addMediaType(
                                                        "application/json",
                                                        new MediaType()
                                                            .schema(
                                                                new Schema<>()
                                                                    .$ref(
                                                                        "#/components/schemas/ReservationResponse")))));
                              }
                            }));
  }
}
