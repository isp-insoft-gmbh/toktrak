package toktrak.tests;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import toktrak.http.RequestContext;

final class RequestContextTest {
  @Test
  void given_fieldsAtTheirLimits_when_creatingContext_then_acceptsThem() {
    var context =
        new RequestContext(
            "r".repeat(64),
            "m".repeat(32),
            "/".repeat(2_048),
            "u".repeat(128),
            "t".repeat(128),
            "d".repeat(16));
    assertEquals(2_048, context.path().length());
    assertNull(new RequestContext("r", "GET", "/", null, null, "dev").userId());
  }

  @Test
  void given_blankOrOversizedField_when_creatingContext_then_namesTheField() {
    assertRejected(
        "requestId exceeds 64 characters", "r".repeat(65), "GET", "/", null, null, "dev");
    assertRejected("requestId is required", " ", "GET", "/", null, null, "dev");
    assertRejected("method exceeds 32 characters", "r", "m".repeat(33), "/", null, null, "dev");
    assertRejected("method is required", "r", "", "/", null, null, "dev");
    assertRejected(
        "path exceeds 2048 characters", "r", "GET", "/".repeat(2_049), null, null, "dev");
    assertRejected("path is required", "r", "GET", " ", null, null, "dev");
    assertRejected("userId exceeds 128 characters", "r", "GET", "/", "u".repeat(129), null, "dev");
    assertRejected("userId is required", "r", "GET", "/", " ", null, "dev");
    assertRejected("tokenId exceeds 128 characters", "r", "GET", "/", null, "t".repeat(129), "dev");
    assertRejected("tokenId is required", "r", "GET", "/", null, " ", "dev");
    assertRejected("mode exceeds 16 characters", "r", "GET", "/", null, null, "d".repeat(17));
    assertRejected("mode is required", "r", "GET", "/", null, null, " ");
  }

  @Test
  void given_context_when_actionReturns_then_bindsContextAndReturnsSameValue() throws IOException {
    var context = RequestContext.create("GET", "/", "dev");
    var value = new Object();
    assertNull(RequestContext.currentOrNull());
    assertSame(
        value,
        RequestContext.with(
            context,
            () -> {
              assertSame(context, RequestContext.currentOrNull());
              return value;
            }));
    assertNull(RequestContext.currentOrNull());
    assertNull(RequestContext.with(context, () -> null));
    assertNull(RequestContext.currentOrNull());
  }

  @Test
  void given_context_when_actionThrowsIoException_then_preservesFailureAndUnbindsContext() {
    var context = RequestContext.create("GET", "/", "dev");
    var failure = new IOException("read failed");
    IOException exception =
        assertThrows(
            IOException.class,
            () ->
                RequestContext.with(
                    context,
                    () -> {
                      assertSame(context, RequestContext.currentOrNull());
                      throw failure;
                    }));
    assertEquals("read failed", exception.getMessage());
    assertSame(failure, exception.getCause().getCause());
    assertNull(RequestContext.currentOrNull());
  }

  @Test
  void given_context_when_actionThrowsRuntimeException_then_propagatesFailureAndUnbindsContext() {
    var context = RequestContext.create("GET", "/", "dev");
    var failure = new IllegalStateException("failed");
    assertSame(
        failure,
        assertThrows(
            IllegalStateException.class,
            () ->
                RequestContext.with(
                    context,
                    () -> {
                      assertSame(context, RequestContext.currentOrNull());
                      throw failure;
                    })));
    assertNull(RequestContext.currentOrNull());
  }

  private static void assertRejected(
      String message,
      String requestId,
      String method,
      String path,
      String userId,
      String tokenId,
      String mode) {
    var exception =
        assertThrows(
            IllegalArgumentException.class,
            () -> new RequestContext(requestId, method, path, userId, tokenId, mode));
    assertEquals(message, exception.getMessage());
  }
}
