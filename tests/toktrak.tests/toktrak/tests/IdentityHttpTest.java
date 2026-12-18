package toktrak.tests;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import toktrak.App;

final class IdentityHttpTest {
  private static final Pattern CSRF = Pattern.compile("name=\\\"csrf\\\" value=\\\"([^\\\"]+)\\\"");
  private static final Pattern TOKEN = Pattern.compile("tt_[A-Za-z0-9_-]{43}");
  private static final Pattern TOKEN_ID =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
  @TempDir Path directory;

  @Test
  void given_developmentLogin_when_managingTrackerToken_then_enforcesCsrfAndRevocation()
      throws Exception {
    try (var app =
        App.start(
            new String[] {},
            Map.of(
                "TOKTRAK_DEV_AUTH", "true",
                "TOKTRAK_DATA_DIR", directory.toString(),
                "TOKTRAK_PORT", "0"),
            directory.getFileSystem())) {
      URI base = URI.create("http://127.0.0.1:" + app.port());
      var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
      HttpResponse<String> signedOutHome = send(client, base.resolve("/"), "GET", null, null, null);
      assertTrue(
          signedOutHome.body().contains("href=\"/login\">Sign in</a>"), signedOutHome.body());
      assertFalse(signedOutHome.body().contains("Signed in"), signedOutHome.body());
      assertEquals(
          302, send(client, base.resolve("/tokens"), "GET", null, null, null).statusCode());
      assertEquals(
          401, send(client, base.resolve("/oauth/callback"), "GET", null, null, null).statusCode());
      HttpResponse<String> login = send(client, base.resolve("/login"), "GET", null, null, null);
      assertEquals(302, login.statusCode());
      assertEquals(
          base.resolve("/tokens").toString(), login.headers().firstValue("Location").orElseThrow());
      String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
      HttpResponse<String> signedInHome =
          send(client, base.resolve("/"), "GET", cookie, null, null);
      assertTrue(signedInHome.body().contains("<h1>Overview</h1>"), signedInHome.body());
      assertNavigation(signedInHome.body(), "/", "Overview");
      assertTrue(signedInHome.body().contains("EUR unavailable · showing USD"));
      assertFalse(signedInHome.body().contains("href=\"/login\">Sign in</a>"), signedInHome.body());
      // Choosing EUR before the first exchange-rate refresh keeps every dashboard page in USD.
      HttpResponse<String> preference =
          send(client, base.resolve("/?currency=EUR"), "GET", cookie, null, null);
      assertEquals(303, preference.statusCode());
      String currency =
          preference.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
      assertEquals("toktrak_currency=EUR", currency);
      for (String path : List.of("/", "/visualizations", "/scope")) {
        HttpResponse<String> eur =
            send(client, base.resolve(path), "GET", cookie + "; " + currency, null, null);
        assertEquals(200, eur.statusCode(), path);
        assertTrue(eur.body().contains("aria-label=\"Show values in EUR\""), eur.body());
        assertFalse(eur.body().contains("Show values in USD"), eur.body());
        assertFalse(eur.body().contains("Showing EUR estimates"), eur.body());
      }

      HttpResponse<String> page = send(client, base.resolve("/tokens"), "GET", cookie, null, null);
      assertEquals(200, page.statusCode());
      assertNavigation(page.body(), "/tokens", "My Tracker");
      assertEquals(
          page.body().getBytes(StandardCharsets.UTF_8).length,
          Integer.parseInt(page.headers().firstValue("Content-Length").orElseThrow()));
      assertEquals(
          200,
          send(client, base.resolve("/tokens?page=1"), "GET", cookie, null, null).statusCode());
      assertEquals(
          400,
          send(client, base.resolve("/tokens?page=0"), "GET", cookie, null, null).statusCode());
      assertEquals(
          400,
          send(client, base.resolve("/tokens?page=2"), "GET", cookie, null, null).statusCode());
      assertEquals(
          400,
          send(client, base.resolve("/tokens?page=1&page=2"), "GET", cookie, null, null)
              .statusCode());
      String csrf = match(CSRF, page.body());
      assertEquals(
          400,
          send(client, base.resolve("/tokens"), "POST", cookie, "label=Laptop&csrf=wrong", null)
              .statusCode());

      HttpResponse<String> created =
          send(
              client,
              base.resolve("/tokens"),
              "POST",
              cookie,
              form(Map.of("label", "Laptop", "csrf", csrf)),
              null);
      assertEquals(201, created.statusCode());
      assertNavigation(created.body(), "/tokens", "My Tracker");
      assertTrue(created.body().contains("data-copy-token"));
      assertTrue(created.body().contains("data-download-tracker"));
      assertTrue(created.body().contains("data-platform=\"win32\""));
      assertTrue(
          created.body().matches("(?s).*/assets/clipboard\\.[0-9a-f]{32}\\.js.*"), created.body());
      assertTrue(
          created.body().matches("(?s).*/assets/platform\\.[0-9a-f]{32}\\.js.*"), created.body());
      String token = match(TOKEN, created.body());
      assertFalse(created.headers().firstValue("Cache-Control").orElseThrow().contains("public"));

      assertEquals(
          200,
          send(client, base.resolve("/api/tracker/verify"), "POST", null, "", "Bearer " + token)
              .statusCode());
      HttpResponse<String> tracker =
          send(client, base.resolve("/api/tracker"), "GET", null, null, "Bearer " + token);
      assertEquals(200, tracker.statusCode());
      assertEquals(
          "text/javascript; charset=utf-8",
          tracker.headers().firstValue("Content-Type").orElseThrow());
      assertEquals(
          sha256(tracker.body()), tracker.headers().firstValue("X-TokTrak-SHA256").orElseThrow());
      assertTrue(tracker.body().contains("const TOKEN = \"" + token + "\";"));
      assertFalse(tracker.body().contains("__TOKTRAK_"));
      HttpResponse<String> usedPage =
          send(client, base.resolve("/tokens"), "GET", cookie, null, null);
      assertTrue(usedPage.body().contains("last used"));
      String tokenId = match(TOKEN_ID, usedPage.body());

      assertEquals(
          400,
          send(
                  client,
                  base.resolve("/tokens/revoke"),
                  "POST",
                  cookie,
                  form(Map.of("tokenId", tokenId, "csrf", "wrong")),
                  null)
              .statusCode());
      assertEquals(
          303,
          send(
                  client,
                  base.resolve("/tokens/revoke"),
                  "POST",
                  cookie,
                  form(Map.of("tokenId", tokenId, "csrf", csrf)),
                  null)
              .statusCode());
      assertEquals(
          401,
          send(client, base.resolve("/api/tracker/verify"), "POST", null, "", "Bearer " + token)
              .statusCode());
      assertEquals(
          401,
          send(client, base.resolve("/api/tracker"), "GET", null, null, "Bearer " + token)
              .statusCode());
      HttpResponse<String> revokedPage =
          send(client, base.resolve("/tokens"), "GET", cookie, null, null);
      assertTrue(
          revokedPage.body().contains("<span class=\"token-status\">revoked</span>"),
          revokedPage.body());
      assertFalse(
          revokedPage.body().contains("name=\"tokenId\" value=\"" + tokenId), revokedPage.body());
      assertEquals(
          400,
          send(client, base.resolve("/logout"), "POST", cookie, form(Map.of("csrf", "wrong")), null)
              .statusCode());
      HttpResponse<String> logout =
          send(client, base.resolve("/logout"), "POST", cookie, form(Map.of("csrf", csrf)), null);
      assertEquals(303, logout.statusCode());
      assertTrue(logout.headers().firstValue("Set-Cookie").orElseThrow().contains("Max-Age=0"));
      assertEquals(
          400,
          send(
                  client,
                  base.resolve("/account/deactivate"),
                  "POST",
                  cookie,
                  form(Map.of("csrf", "wrong")),
                  null)
              .statusCode());
      HttpResponse<String> deactivated =
          send(
              client,
              base.resolve("/account/deactivate"),
              "POST",
              cookie,
              form(Map.of("csrf", csrf)),
              null);
      assertEquals(303, deactivated.statusCode());
      assertTrue(
          deactivated.headers().allValues("Set-Cookie").stream()
              .anyMatch(value -> value.contains("Max-Age=0")));
      assertEquals(
          401, send(client, base.resolve("/api/auth"), "GET", cookie, null, null).statusCode());
    }
  }

  private static HttpResponse<String> send(
      HttpClient client, URI uri, String method, String cookie, String form, String authorization)
      throws Exception {
    var request = HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(2));
    if (cookie != null) request.header("Cookie", cookie);
    if (authorization != null) request.header("Authorization", authorization);
    if (form == null) {
      request.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      request
          .header("Content-Type", "application/x-www-form-urlencoded")
          .method(method, HttpRequest.BodyPublishers.ofString(form));
    }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static void assertNavigation(String html, String currentPath, String currentLabel) {
    assertTrue(html.contains("href=\"/\""), html);
    assertTrue(html.contains("href=\"/visualizations\""), html);
    assertTrue(html.contains("href=\"/tokens\""), html);
    assertTrue(html.contains("href=\"/scope\""), html);
    assertTrue(
        html.contains(
            "href=\"" + currentPath + "\" aria-current=\"page\">" + currentLabel + "</a>"),
        html);
  }

  private static String sha256(String value) throws Exception {
    return HexFormat.of()
        .formatHex(
            MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
  }

  private static String form(Map<String, String> fields) {
    return fields.entrySet().stream()
        .map(entry ->
            URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8)
                + "="
                + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
        .collect(java.util.stream.Collectors.joining("&"));
  }

  private static String match(Pattern pattern, String value) {
    var matcher = pattern.matcher(value);
    assertTrue(matcher.find(), value);
    return matcher.groupCount() == 0 ? matcher.group() : matcher.group(1);
  }
}
