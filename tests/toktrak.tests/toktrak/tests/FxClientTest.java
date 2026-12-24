package toktrak.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import toktrak.fx.FxClient;

final class FxClientTest {
  @Test
  void given_providerRedirect_when_fetchingRate_then_rejectsWithoutContactingDestination()
      throws Exception {
    var destinationRequests = new AtomicInteger();
    HttpServer provider =
        HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 8);
    HttpServer destination =
        HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 8);
    destination.createContext(
        "/latest",
        exchange -> {
          destinationRequests.incrementAndGet();
          byte[] body =
              "{\"date\":\"2026-07-14\",\"rates\":{\"EUR\":0.92}}".getBytes(StandardCharsets.UTF_8);
          try (exchange) {
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
          }
        });
    provider.createContext(
        "/latest",
        exchange -> {
          try (exchange) {
            exchange
                .getResponseHeaders()
                .set(
                    "Location",
                    "http://127.0.0.1:" + destination.getAddress().getPort() + "/latest");
            exchange.sendResponseHeaders(302, -1);
          }
        });
    provider.start();
    destination.start();
    try {
      var client =
          new FxClient(
              URI.create("http://127.0.0.1:" + provider.getAddress().getPort() + "/latest"));
      var failure = assertThrows(IllegalStateException.class, client::fetch);
      assertEquals("FX request failed", failure.getMessage());
      assertEquals(0, destinationRequests.get());
    } finally {
      provider.stop(0);
      destination.stop(0);
    }
  }

  @Test
  void given_rateOutsideAllowedRange_when_constructing_then_rejectsRate() {
    for (String value : List.of("0", "-0.01", "10.01")) {
      var decimal = new BigDecimal(value);
      var failure =
          assertThrows(
              IllegalArgumentException.class,
              () -> new FxClient.Rate(LocalDate.parse("2026-07-14"), decimal));
      assertEquals("FX rate is invalid", failure.getMessage());
    }
  }

  @Test
  void given_rateWithinStorageLimit_when_constructing_then_preservesDecimalValue() {
    for (String value : List.of("0.92", "1", "1e1", "1e-62", "10." + "0".repeat(61))) {
      var decimal = new BigDecimal(value);
      var rate = new FxClient.Rate(LocalDate.parse("2026-07-14"), decimal);
      assertEquals(decimal, rate.eurPerUsd());
    }
  }

  @Test
  void given_rateOutsideStorageLimit_when_constructing_then_rejectsWithoutExpansion() {
    for (String value : List.of("1e-63", "1e-2147483647", "10." + "0".repeat(62))) {
      var decimal = new BigDecimal(value);
      var failure =
          assertThrows(
              IllegalArgumentException.class,
              () -> new FxClient.Rate(LocalDate.parse("2026-07-14"), decimal));
      assertEquals("FX rate exceeds storage limit", failure.getMessage());
    }
  }

  @Test
  void given_compactRateBeyondStorageLimit_when_fetching_then_rejectsBeforeDecimalExpansion()
      throws Exception {
    HttpServer server =
        HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 8);
    server.createContext(
        "/latest",
        exchange -> {
          byte[] body =
              "{\"date\":\"2026-07-14\",\"rates\":{\"EUR\":1e-63}}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, body.length);
          try (var output = exchange.getResponseBody()) {
            output.write(body);
          }
        });
    server.start();
    try {
      var client =
          new FxClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/latest"));
      var failure = assertThrows(IllegalStateException.class, client::fetch);
      assertEquals("FX response is invalid", failure.getMessage());
    } finally {
      server.stop(0);
    }
  }
}
