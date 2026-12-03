package toktrak.tests;

import static org.junit.jupiter.api.Assertions.*;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import toktrak.ClockSource;
import toktrak.auth.OidcClient;
import toktrak.json.Json;

final class OidcClientTest {
  private static final Instant NOW = Instant.parse("2026-07-10T12:00:00Z");

  @Test
  void given_fakeProvider_when_completingAuthorizationCodeFlow_then_validatesPkceAndClaims()
      throws Exception {
    RSAKey key = rsaKey();
    var transaction = new AtomicReference<OidcClient.Transaction>();
    var tokenRequest = new AtomicReference<String>();
    var domain = new AtomicReference<>("example.com");
    HttpServer provider =
        HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 16);
    String issuer = "http://127.0.0.1:" + provider.getAddress().getPort();
    provider.createContext(
        "/.well-known/openid-configuration",
        exchange ->
            json(
                exchange,
                Json.write(
                    Map.of(
                        "issuer", issuer,
                        "authorization_endpoint", issuer + "/authorize",
                        "token_endpoint", issuer + "/token",
                        "jwks_uri", issuer + "/jwks"))));
    provider.createContext(
        "/jwks", exchange -> json(exchange, new JWKSet(key.toPublicJWK()).toString()));
    provider.createContext(
        "/token",
        exchange -> {
          tokenRequest.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          json(
              exchange,
              Json.write(
                  Map.of("id_token", token(key, issuer, transaction.get().nonce(), domain.get()))));
        });
    provider.start();
    try {
      var client =
          new OidcClient(
              URI.create(issuer + "/.well-known/openid-configuration"),
              "client",
              "secret",
              "example.com",
              ClockSource.fixed(NOW));
      URI callback = URI.create("http://127.0.0.1/callback");
      OidcClient.Authorization authorization = client.begin(callback);
      transaction.set(authorization.transaction());
      Map<String, String> authorizationQuery =
          OidcClient.parseForm(authorization.redirectUri().getRawQuery());
      String expectedChallenge =
          java.util.Base64.getUrlEncoder()
              .withoutPadding()
              .encodeToString(
                  java.security.MessageDigest.getInstance("SHA-256")
                      .digest(
                          authorization
                              .transaction()
                              .verifier()
                              .getBytes(StandardCharsets.US_ASCII)));
      assertEquals("S256", authorizationQuery.get("code_challenge_method"));
      assertEquals(expectedChallenge, authorizationQuery.get("code_challenge"));

      OidcClient.Profile profile =
          client.complete(
              callback,
              "code=valid&state=" + authorization.transaction().state(),
              authorization.transaction());
      assertEquals("subject-1", profile.key().subject());
      assertEquals("user@example.com", profile.email());
      assertTrue(
          tokenRequest.get().contains("code_verifier=" + authorization.transaction().verifier()));

      domain.set("attacker.example");
      OidcClient.Authorization rejected = client.begin(callback);
      assertNotEquals(authorization.transaction().state(), rejected.transaction().state());
      assertNotEquals(authorization.transaction().nonce(), rejected.transaction().nonce());
      assertNotEquals(authorization.transaction().verifier(), rejected.transaction().verifier());
      transaction.set(rejected.transaction());
      assertThrows(
          IllegalArgumentException.class,
          () ->
              client.complete(
                  callback,
                  "code=valid&state=" + rejected.transaction().state(),
                  rejected.transaction()));
    } finally {
      provider.stop(0);
    }
  }

  @Test
  void
      given_authorizationEndpointQuery_when_beginningLogin_then_preservesProviderAndOAuthParameters()
          throws Exception {
    var endpointQuery = new AtomicReference<>("?tenant=example%2Fteam&prompt=login");
    HttpServer provider =
        HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 16);
    String issuer = "http://127.0.0.1:" + provider.getAddress().getPort();
    provider.createContext(
        "/.well-known/openid-configuration",
        exchange ->
            json(
                exchange,
                Json.write(
                    Map.of(
                        "issuer", issuer,
                        "authorization_endpoint", issuer + "/authorize" + endpointQuery.get(),
                        "token_endpoint", issuer + "/token",
                        "jwks_uri", issuer + "/jwks"))));
    provider.start();
    try {
      var client =
          new OidcClient(
              URI.create(issuer + "/.well-known/openid-configuration"),
              "client",
              "secret",
              "example.com",
              ClockSource.fixed(NOW));
      URI callback = URI.create("http://127.0.0.1/callback");
      for (String suffix : java.util.List.of("?tenant=example%2Fteam&prompt=login", "?", "")) {
        endpointQuery.set(suffix);
        OidcClient.Authorization authorization = client.begin(callback);
        Map<String, String> query = OidcClient.parseForm(authorization.redirectUri().getRawQuery());
        assertEquals("client", query.get("client_id"));
        assertEquals(callback.toString(), query.get("redirect_uri"));
        assertEquals("code", query.get("response_type"));
        assertEquals("openid email profile", query.get("scope"));
        assertEquals(authorization.transaction().state(), query.get("state"));
        assertEquals(authorization.transaction().nonce(), query.get("nonce"));
        assertEquals("S256", query.get("code_challenge_method"));
        if (suffix.contains("tenant")) {
          assertEquals("example/team", query.get("tenant"));
          assertEquals("login", query.get("prompt"));
          assertTrue(
              authorization.redirectUri().getRawQuery().startsWith(suffix.substring(1) + "&"));
          assertEquals(10, query.size());
        } else {
          assertEquals(8, query.size());
        }
      }
    } finally {
      provider.stop(0);
    }
  }

  @Test
  void given_fakeProvider_when_idTokenClaimsViolatePolicy_then_rejectsEachClaimViolation()
      throws Exception {
    RSAKey key = rsaKey();
    var transaction = new AtomicReference<OidcClient.Transaction>();
    var customizer =
        new AtomicReference<java.util.function.UnaryOperator<JWTClaimsSet.Builder>>(
            builder -> builder);
    HttpServer provider =
        HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 16);
    String issuer = "http://127.0.0.1:" + provider.getAddress().getPort();
    provider.createContext(
        "/.well-known/openid-configuration",
        exchange ->
            json(
                exchange,
                Json.write(
                    Map.of(
                        "issuer", issuer,
                        "authorization_endpoint", issuer + "/authorize",
                        "token_endpoint", issuer + "/token",
                        "jwks_uri", issuer + "/jwks"))));
    provider.createContext(
        "/jwks", exchange -> json(exchange, new JWKSet(key.toPublicJWK()).toString()));
    provider.createContext(
        "/token",
        exchange ->
            json(
                exchange,
                Json.write(
                    Map.of(
                        "id_token",
                        token(key, issuer, transaction.get().nonce(), customizer.get())))));
    provider.start();
    try {
      var client =
          new OidcClient(
              URI.create(issuer + "/.well-known/openid-configuration"),
              "client",
              "secret",
              "example.com",
              ClockSource.fixed(NOW));
      URI callback = URI.create("http://127.0.0.1/callback");

      // A multi-audience token is accepted only when azp names this client.
      customizer.set(
          builder -> builder.audience(java.util.List.of("client", "other")).claim("azp", "client"));
      assertEquals("subject-1", complete(client, callback, transaction).key().subject());
      assertThrows(
          IllegalArgumentException.class,
          () -> {
            customizer.set(builder -> builder.audience(java.util.List.of("client", "other")));
            complete(client, callback, transaction);
          });

      // Even a single-audience token must not name another authorized party.
      customizer.set(builder -> builder.claim("azp", "client"));
      assertEquals("subject-1", complete(client, callback, transaction).key().subject());
      customizer.set(builder -> builder.claim("azp", "other"));
      assertThrows(IllegalArgumentException.class, () -> complete(client, callback, transaction));

      // A future not-before claim is rejected; one within clock skew is accepted.
      customizer.set(builder -> builder.notBeforeTime(Date.from(NOW)));
      assertEquals("user@example.com", complete(client, callback, transaction).email());
      assertThrows(
          IllegalArgumentException.class,
          () -> {
            customizer.set(builder -> builder.notBeforeTime(Date.from(NOW.plusSeconds(360))));
            complete(client, callback, transaction);
          });

      // An address without a local part must not pass the allowed-domain check.
      assertThrows(
          IllegalArgumentException.class,
          () -> {
            customizer.set(builder -> builder.claim("email", "@example.com"));
            complete(client, callback, transaction);
          });
    } finally {
      provider.stop(0);
    }
  }

  @Test
  void given_insecureOrMalformedUris_when_constructingAndBeginningFlows_then_rejectsEachUri() {
    var clock = ClockSource.fixed(NOW);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new OidcClient(
                URI.create("http://attacker.example/.well-known/openid-configuration"),
                "client",
                "secret",
                "example.com",
                clock));
    var client =
        new OidcClient(
            URI.create("http://localhost:1/.well-known/openid-configuration"),
            "client",
            "secret",
            "example.com",
            clock);
    assertThrows(IllegalArgumentException.class, () -> client.begin(URI.create("/callback")));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.begin(URI.create("http://127.0.0.1/callback?extra=1")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            client.complete(
                URI.create("http://127.0.0.1/callback#fragment"),
                "code=valid&state=state-1",
                new OidcClient.Transaction("state-1", "nonce-1", "verifier-1")));
  }

  @Test
  void given_invalidFormValues_when_parsingProviderInput_then_rejectsBoundedMalformedValues() {
    assertEquals(Map.of(), OidcClient.parseForm(""));
    assertEquals(
        Map.of("a", "b".repeat(8 * 1024 - 2)),
        OidcClient.parseForm("a=" + "b".repeat(8 * 1024 - 2)));
    assertEquals(Map.of("a".repeat(128), "b"), OidcClient.parseForm("a".repeat(128) + "=b"));
    assertEquals(
        64,
        OidcClient.parseForm(
                java.util.stream.IntStream.range(0, 64)
                    .mapToObj(index -> "a" + index + "=b")
                    .collect(java.util.stream.Collectors.joining("&")))
            .size());
    assertThrows(IllegalArgumentException.class, () -> OidcClient.parseForm(null));
    assertThrows(
        IllegalArgumentException.class, () -> OidcClient.parseForm("x".repeat(8 * 1024 + 1)));
    assertThrows(IllegalArgumentException.class, () -> OidcClient.parseForm("missing-equals"));
    assertThrows(IllegalArgumentException.class, () -> OidcClient.parseForm("%20=value"));
    assertThrows(IllegalArgumentException.class, () -> OidcClient.parseForm("a=1&a=2"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            OidcClient.parseForm(
                java.util.Collections.nCopies(65, "a=b").stream()
                    .collect(java.util.stream.Collectors.joining("&"))));
  }

  @Test
  void given_callbackWithWrongState_when_completingFlow_then_rejectsBeforeTokenExchange()
      throws Exception {
    HttpServer provider =
        HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 16);
    String issuer = "http://127.0.0.1:" + provider.getAddress().getPort();
    provider.createContext(
        "/.well-known/openid-configuration",
        exchange ->
            json(
                exchange,
                Json.write(
                    Map.of(
                        "issuer", issuer,
                        "authorization_endpoint", issuer + "/authorize",
                        "token_endpoint", issuer + "/token",
                        "jwks_uri", issuer + "/jwks"))));
    provider.start();
    try {
      var client =
          new OidcClient(
              URI.create(issuer + "/.well-known/openid-configuration"),
              "client",
              "secret",
              "example.com",
              ClockSource.fixed(NOW));
      URI callback = URI.create("http://127.0.0.1/callback");
      OidcClient.Authorization authorization = client.begin(callback);
      assertThrows(
          IllegalArgumentException.class,
          () -> client.complete(callback, "code=valid&state=wrong", authorization.transaction()));
    } finally {
      provider.stop(0);
    }
  }

  @Test
  void given_mismatchedOidcIssuer_when_completingLogin_then_rejectsBeforeTokenExchange()
      throws Exception {
    var tokenRequests = new AtomicInteger();
    var metadataIssuer = new AtomicReference<String>();
    HttpServer discovery =
        HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 16);
    HttpServer claimedIssuer =
        HttpServer.create(new InetSocketAddress(InetAddress.ofLiteral("127.0.0.1"), 0), 16);
    String discoveryOrigin = "http://127.0.0.1:" + discovery.getAddress().getPort();
    String claimedOrigin = "http://127.0.0.1:" + claimedIssuer.getAddress().getPort();
    metadataIssuer.set(discoveryOrigin + "/");
    discovery.createContext(
        "/.well-known/openid-configuration",
        exchange -> {
          String issuer = metadataIssuer.get();
          String endpointOrigin =
              issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
          json(
              exchange,
              Json.write(
                  Map.of(
                      "issuer", issuer,
                      "authorization_endpoint", endpointOrigin + "/authorize",
                      "token_endpoint", endpointOrigin + "/token",
                      "jwks_uri", endpointOrigin + "/jwks")));
        });
    claimedIssuer.createContext(
        "/token",
        exchange -> {
          tokenRequests.incrementAndGet();
          json(exchange, "{}");
        });
    discovery.start();
    claimedIssuer.start();
    try {
      var client =
          new OidcClient(
              URI.create(discoveryOrigin + "/.well-known/openid-configuration"),
              "client",
              "secret",
              "example.com",
              ClockSource.fixed(NOW));
      URI callback = URI.create("http://127.0.0.1/callback");
      OidcClient.Authorization authorization = client.begin(callback);
      metadataIssuer.set(claimedOrigin);

      var failure =
          assertThrows(
              IllegalStateException.class,
              () ->
                  client.complete(
                      callback,
                      "code=valid&state=" + authorization.transaction().state(),
                      authorization.transaction()));

      assertEquals("OIDC discovery is invalid", failure.getMessage());
      assertEquals(0, tokenRequests.get());
    } finally {
      discovery.stop(0);
      claimedIssuer.stop(0);
    }
  }

  private static RSAKey rsaKey() throws Exception {
    var generator = new RSAKeyGenerator(2_048);
    generator.keyID("key-1");
    return generator.generate();
  }

  private static OidcClient.Profile complete(
      OidcClient client, URI callback, AtomicReference<OidcClient.Transaction> transaction) {
    OidcClient.Authorization authorization = client.begin(callback);
    transaction.set(authorization.transaction());
    return client.complete(
        callback,
        "code=valid&state=" + authorization.transaction().state(),
        authorization.transaction());
  }

  private static String token(RSAKey key, String issuer, String nonce, String domain)
      throws IOException {
    return token(key, issuer, nonce, builder -> builder.claim("hd", domain));
  }

  private static String token(
      RSAKey key,
      String issuer,
      String nonce,
      java.util.function.UnaryOperator<JWTClaimsSet.Builder> customizer)
      throws IOException {
    JWTClaimsSet.Builder builder =
        new JWTClaimsSet.Builder()
            .issuer(issuer)
            .subject("subject-1")
            .audience("client")
            .issueTime(Date.from(NOW))
            .expirationTime(Date.from(NOW.plusSeconds(300)))
            .claim("nonce", nonce)
            .claim("email", "user@example.com")
            .claim("email_verified", true)
            .claim("hd", "example.com")
            .claim("name", "Example User");
    var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(),
            customizer.apply(builder).build());
    try {
      jwt.sign(new RSASSASigner(key));
      return jwt.serialize();
    } catch (com.nimbusds.jose.JOSEException exception) {
      throw new IOException("cannot sign test token", exception);
    }
  }

  private static void json(HttpExchange exchange, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, bytes.length);
    try (var output = exchange.getResponseBody()) {
      output.write(bytes);
    }
  }
}
