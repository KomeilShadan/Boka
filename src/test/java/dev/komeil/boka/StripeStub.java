package dev.komeil.boka;

import com.sun.net.httpserver.*;
import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import tools.jackson.databind.json.JsonMapper;

final class StripeStub implements AutoCloseable {
  private final HttpServer server;
  private final ExecutorService threads =
      Executors.newFixedThreadPool(4, Thread.ofPlatform().daemon().factory());
  private final JsonMapper json = JsonMapper.builder().build();
  private final Map<String, Stored> requests = new HashMap<>();
  private final Map<String, Map<String, Object>> sessions = new HashMap<>();
  final AtomicBoolean pauseReadNext = new AtomicBoolean();
  final AtomicBoolean stallBodyNext = new AtomicBoolean();
  final AtomicBoolean timeoutNext = new AtomicBoolean();
  final AtomicBoolean pauseNext = new AtomicBoolean();
  final AtomicBoolean oversizedNext = new AtomicBoolean();
  final AtomicReference<String> account = new AtomicReference<>("acct_localstub");
  volatile CountDownLatch received = new CountDownLatch(1);
  volatile CountDownLatch release = new CountDownLatch(1);

  StripeStub() {
    try {
      server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", this::handle);
      server.setExecutor(threads);
      server.start();
    } catch (IOException failure) {
      throw new IllegalStateException(failure);
    }
  }

  String baseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  void properties(DynamicPropertyRegistry registry) {
    registry.add("boka.payment.enabled", () -> "true");
    registry.add("boka.payment.account-id", () -> "acct_localstub");
    registry.add("boka.payment.api-key", () -> "sk_test_localstub");
    registry.add("boka.payment.stub", () -> "true");
    registry.add("boka.payment.base-url", this::baseUrl);
    registry.add("boka.payment.webhook-secrets", () -> "whsec_localstubsecret");
    registry.add("boka.payment.worker-enabled", () -> "false");
  }

  synchronized String sessionId(String key) {
    return requests.get(key).id();
  }

  synchronized void changeIntent(String id, String field, Object value) {
    var intent = new HashMap<String, Object>();
    if (!(sessions.get(id).get("payment_intent") instanceof Map<?, ?> previous))
      throw new IllegalStateException("No test intent");
    previous.forEach((key, item) -> intent.put(key.toString(), item));
    intent.put(field, value);
    sessions.get(id).put("payment_intent", intent);
  }

  synchronized int creations() {
    return requests.size();
  }

  synchronized String body(String key) {
    return requests.get(key).body();
  }

  void resetFailures() {
    pauseReadNext.set(false);
    stallBodyNext.set(false);
    timeoutNext.set(false);
    pauseNext.set(false);
    oversizedNext.set(false);
    account.set("acct_localstub");
    received = new CountDownLatch(1);
    release = new CountDownLatch(1);
  }

  synchronized void pay(String id) {
    var session = sessions.get(id);
    session.put("status", "complete");
    session.put("payment_status", "paid");
    session.put("url", null);
    session.put(
        "payment_intent",
        Map.of(
            "id",
            "pi_" + UUID.randomUUID().toString().replace("-", ""),
            "status",
            "succeeded",
            "livemode",
            false,
            "currency",
            session.get("currency"),
            "amount_received",
            session.get("amount_total"),
            "metadata",
            session.get("metadata")));
  }

  synchronized void change(String id, String field, Object value) {
    sessions.get(id).put(field, value);
  }

  synchronized Event event(String id, String eventId, long timestamp) {
    var payload =
        json.writeValueAsBytes(
            Map.of(
                "id",
                eventId,
                "type",
                "checkout.session.completed",
                "livemode",
                false,
                "api_version",
                "2026-11-18.endive",
                "data",
                Map.of("object", new HashMap<>(sessions.get(id)))));
    return new Event(payload, signature(payload, timestamp));
  }

  static String signature(byte[] payload, long timestamp) {
    try {
      var mac = javax.crypto.Mac.getInstance("HmacSHA256");
      mac.init(
          new javax.crypto.spec.SecretKeySpec(
              "whsec_localstubsecret".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
      mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
      return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(mac.doFinal(payload));
    } catch (java.security.GeneralSecurityException failure) {
      throw new IllegalStateException(failure);
    }
  }

  record Event(byte[] payload, String signature) {}

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      if (!"Bearer sk_test_localstub".equals(exchange.getRequestHeaders().getFirst("Authorization"))
          || !"2026-11-18.endive".equals(exchange.getRequestHeaders().getFirst("Stripe-Version"))) {
        respond(exchange, 401, Map.of("error", "invalid test authentication"));
        return;
      }
      var path = exchange.getRequestURI().getPath();
      if (path.equals("/v1/account")) {
        respond(exchange, 200, Map.of("id", account.get()));
        return;
      }
      if (path.startsWith("/v1/checkout/sessions/") && exchange.getRequestMethod().equals("GET")) {
        Map<String, Object> result;
        synchronized (this) {
          result = sessions.get(path.substring("/v1/checkout/sessions/".length()));
          result = result == null ? null : new HashMap<>(result);
        }
        if (pauseReadNext.compareAndSet(true, false)) {
          received.countDown();
          try {
            if (!release.await(4, TimeUnit.SECONDS))
              throw new IOException("Stub read pause timed out");
          } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException(failure);
          }
        }
        respond(
            exchange,
            result == null ? 404 : 200,
            result == null ? Map.of("error", "missing") : result);
        return;
      }
      if (!path.equals("/v1/checkout/sessions") || !exchange.getRequestMethod().equals("POST")) {
        respond(exchange, 404, Map.of());
        return;
      }
      var body = new String(exchange.getRequestBody().readNBytes(8193), StandardCharsets.UTF_8);
      if (body.length() > 8192) {
        respond(exchange, 413, Map.of());
        return;
      }
      var key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
      var parameters = form(body);
      Map<String, Object> result;
      synchronized (this) {
        var stored = requests.get(key);
        if (stored != null && !stored.body().equals(body)) {
          respond(exchange, 400, Map.of("error", "idempotency mismatch"));
          return;
        }
        if (stored == null) {
          var id = "cs_test_" + UUID.randomUUID().toString().replace("-", "");
          var data = new HashMap<String, Object>();
          data.put("id", id);
          data.put("url", baseUrl() + "/checkout/" + id);
          data.put("mode", "payment");
          data.put("livemode", false);
          data.put("status", "open");
          data.put("payment_status", "unpaid");
          data.put("client_reference_id", parameters.get("client_reference_id"));
          data.put(
              "metadata",
              Map.of(
                  "operation_id",
                  parameters.get("metadata[operation_id]"),
                  "order_id",
                  parameters.get("metadata[order_id]")));
          data.put("currency", parameters.get("line_items[0][price_data][currency]"));
          data.put(
              "amount_total",
              Long.parseLong(parameters.get("line_items[0][price_data][unit_amount]")));
          data.put("payment_intent", null);
          sessions.put(id, data);
          stored = new Stored(body, id);
          requests.put(key, stored);
        }
        result = new HashMap<>(sessions.get(stored.id()));
      }
      received.countDown();
      if (pauseNext.compareAndSet(true, false)) {
        try {
          if (!release.await(4, TimeUnit.SECONDS)) throw new IOException("Stub pause timed out");
        } catch (InterruptedException failure) {
          Thread.currentThread().interrupt();
          throw new IOException(failure);
        }
      }
      if (timeoutNext.compareAndSet(true, false)) {
        try {
          Thread.sleep(6000);
        } catch (InterruptedException failure) {
          Thread.currentThread().interrupt();
          return;
        }
      }
      if (oversizedNext.compareAndSet(true, false)) result.put("padding", "x".repeat(70000));
      if (stallBodyNext.compareAndSet(true, false)) {
        var bytes = json.writeValueAsBytes(result);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes, 0, 1);
        exchange.getResponseBody().flush();
        try {
          Thread.sleep(12000);
        } catch (InterruptedException failure) {
          Thread.currentThread().interrupt();
          return;
        }
        exchange.getResponseBody().write(bytes, 1, bytes.length - 1);
        return;
      }
      respond(exchange, 200, result);
    }
  }

  private Map<String, String> form(String body) {
    var result = new HashMap<String, String>();
    for (String part : body.split("&")) {
      var entry = part.split("=", 2);
      result.put(
          URLDecoder.decode(entry[0], StandardCharsets.UTF_8),
          URLDecoder.decode(entry[1], StandardCharsets.UTF_8));
    }
    return result;
  }

  private void respond(HttpExchange exchange, int status, Object body) throws IOException {
    var bytes = json.writeValueAsBytes(body);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, bytes.length);
    exchange.getResponseBody().write(bytes);
  }

  @Override
  public void close() {
    server.stop(0);
    threads.shutdownNow();
  }

  private record Stored(String body, String id) {}
}
