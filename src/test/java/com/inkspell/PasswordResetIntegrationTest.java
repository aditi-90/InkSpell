package com.inkspell;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.inkspell.dao.Sql;
import com.inkspell.service.EmailService;
import com.inkspell.service.PasswordResetService;
import com.inkspell.util.Passwords;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;

class PasswordResetIntegrationTest {

  private HttpServer mockBrevoServer;

  @AfterEach
  void tearDown() {
    if (mockBrevoServer != null) {
      mockBrevoServer.stop(0);
    }
  }

  private EmailService createMockBrevoService(
      int statusCode,
      String responseBody,
      AtomicReference<String> capturedApiKey,
      AtomicReference<String> capturedContentType,
      AtomicReference<JsonObject> capturedPayload)
      throws IOException {
    mockBrevoServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    mockBrevoServer.createContext(
        "/v3/smtp/email",
        exchange -> {
          assertEquals("POST", exchange.getRequestMethod());
          if (capturedApiKey != null) {
            capturedApiKey.set(exchange.getRequestHeaders().getFirst("api-key"));
          }
          if (capturedContentType != null) {
            capturedContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
          }
          byte[] reqBytes = exchange.getRequestBody().readAllBytes();
          if (capturedPayload != null) {
            capturedPayload.set(
                JsonParser.parseString(new String(reqBytes, StandardCharsets.UTF_8))
                    .getAsJsonObject());
          }
          byte[] respBytes = responseBody.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().set("Content-Type", "application/json");
          exchange.sendResponseHeaders(statusCode, respBytes.length);
          exchange.getResponseBody().write(respBytes);
          exchange.close();
        });
    mockBrevoServer.start();
    String endpoint =
        "http://127.0.0.1:" + mockBrevoServer.getAddress().getPort() + "/v3/smtp/email";
    return new EmailService(
        HttpClient.newHttpClient(),
        endpoint,
        () -> "xkeysib-test-key-123456",
        () -> "InkSpell <noreply@example.com>");
  }

  @Test
  void emailServiceRejectsWhenUnconfigured() {
    EmailService unconfigured =
        new EmailService(
            HttpClient.newHttpClient(),
            "https://api.brevo.com/v3/smtp/email",
            () -> "",
            () -> "");
    assertFalse(unconfigured.isConfigured());
    EmailService.EmailResult res =
        unconfigured.sendPasswordResetEmail(
            "reader@example.com", "Reader", "https://inkspell.example/reset-password?token=abc", 15);
    assertFalse(res.sent());
    assertNotNull(res.errorMessage());
  }

  @Test
  void emailServiceSendsAndParsesBrevoResponseAndHandlesRejection() throws Exception {
    AtomicReference<String> apiKey = new AtomicReference<>();
    AtomicReference<String> contentType = new AtomicReference<>();
    AtomicReference<JsonObject> payload = new AtomicReference<>();

    EmailService okService =
        createMockBrevoService(201, "{\"messageId\":\"<brevo_msg_987@smtp-relay.mailin.fr>\"}", apiKey, contentType, payload);
    assertTrue(okService.isConfigured());

    EmailService.EmailResult okRes =
        okService.sendPasswordResetEmail(
            "alice@example.com",
            "Alice <script>alert(1)</script>",
            "https://inkspell.onrender.com/reset-password?token=tok123",
            15);

    assertTrue(okRes.sent());
    assertEquals(201, okRes.statusCode());
    assertEquals("<brevo_msg_987@smtp-relay.mailin.fr>", okRes.messageId());
    assertEquals("xkeysib-test-key-123456", apiKey.get());
    assertEquals("application/json", contentType.get());
    assertEquals("InkSpell", payload.get().getAsJsonObject("sender").get("name").getAsString());
    assertEquals("noreply@example.com", payload.get().getAsJsonObject("sender").get("email").getAsString());
    assertEquals("alice@example.com", payload.get().getAsJsonArray("to").get(0).getAsJsonObject().get("email").getAsString());
    assertTrue(payload.get().has("subject"));
    assertTrue(payload.get().get("htmlContent").getAsString().contains("https://inkspell.onrender.com/reset-password?token=tok123"));
    assertTrue(payload.get().get("htmlContent").getAsString().contains("15 minutes"));
    assertFalse(payload.get().get("htmlContent").getAsString().contains("<script>"));
    assertTrue(payload.get().get("textContent").getAsString().contains("https://inkspell.onrender.com/reset-password?token=tok123"));
    mockBrevoServer.stop(0);

    EmailService errService =
        createMockBrevoService(
            401,
            "{\"code\":\"unauthorized\",\"message\":\"Key not found\"}",
            null,
            null,
            null);
    EmailService.EmailResult failRes =
        errService.sendPasswordResetEmail(
            "alice@example.com",
            "Alice",
            "https://inkspell.onrender.com/reset-password?token=tok123",
            15);
    assertFalse(failRes.sent());
    assertEquals(401, failRes.statusCode());
    assertEquals("Key not found", failRes.errorMessage());
  }

  @Test
  void fullPasswordResetDatabaseWorkflowAndSecurityChecks() throws Exception {
    String email = "reset_test_" + System.currentTimeMillis() + "@example.com";
    String oldPassword = "OldPassword123";
    String newPassword = "NewPassword456";
    long userId = 0;

    try {
      Sql.update(
          "INSERT INTO users(full_name, email, password_hash) VALUES(?, ?, ?)",
          "Reset Tester",
          email,
          Passwords.hash(oldPassword));
      var uRows = Sql.query("SELECT id FROM users WHERE email = ?", email);
      assertFalse(uRows.isEmpty());
      userId = ((Number) uRows.getFirst().get("id")).longValue();

      // 1. Provider rejection must NOT claim email sent and must invalidate token
      EmailService rejectingService =
          createMockBrevoService(
              403, "{\"message\":\"Invalid API key\"}", null, null, null);
      PasswordResetService failingResetService = new PasswordResetService(rejectingService);
      PasswordResetService.RequestResult failReq =
          failingResetService.requestPasswordReset(email, "https://inkspell.onrender.com");
      assertFalse(failReq.success());
      mockBrevoServer.stop(0);

      // Verify undelivered token was marked used
      var undeliveredTokens =
          Sql.query("SELECT used FROM password_reset_tokens WHERE user_id = ?", userId);
      assertFalse(undeliveredTokens.isEmpty());
      assertTrue(isUsed(undeliveredTokens.getFirst().get("used")));

      // 2. Unregistered email must return generic confirmation without calling provider
      AtomicReference<JsonObject> unregisteredPayload = new AtomicReference<>();
      EmailService spyService =
          createMockBrevoService(201, "{\"messageId\":\"msg_ok\"}", null, null, unregisteredPayload);
      PasswordResetService service = new PasswordResetService(spyService);

      PasswordResetService.RequestResult unknownReq =
          service.requestPasswordReset(
              "nonexistent_" + System.currentTimeMillis() + "@example.com",
              "https://inkspell.onrender.com");
      assertTrue(unknownReq.success());
      assertEquals(PasswordResetService.GENERIC_CONFIRMATION, unknownReq.message());
      assertNull(unregisteredPayload.get(), "No email should be dispatched for unregistered email");

      // 3. Valid registered reset request creates hashed token and sends link using APP_BASE_URL
      PasswordResetService.RequestResult validReq =
          service.requestPasswordReset(email, "https://inkspell.onrender.com");
      assertTrue(validReq.success());
      assertEquals(PasswordResetService.GENERIC_CONFIRMATION, validReq.message());
      assertNotNull(unregisteredPayload.get());

      String html = unregisteredPayload.get().get("htmlContent").getAsString();
      int tokenIdx = html.indexOf("/reset-password?token=");
      assertTrue(tokenIdx > 0, "Reset email must include /reset-password?token= link");
      String afterPrefix = html.substring(tokenIdx + "/reset-password?token=".length());
      String rawToken = afterPrefix.split("[\"\\s<]")[0];
      assertFalse(html.contains("localhost"), "Production link must use APP_BASE_URL, not localhost");

      // Token in DB must be hashed, NOT plaintext
      String expectedHash = PasswordResetService.hashToken(rawToken);
      var dbTokens =
          Sql.query(
              "SELECT id, token_hash, used, expires_at FROM password_reset_tokens WHERE token_hash = ?",
              expectedHash);
      assertEquals(1, dbTokens.size());
      assertNotEquals(rawToken, dbTokens.getFirst().get("token_hash"));
      assertFalse(isUsed(dbTokens.getFirst().get("used")));

      // 4. Token validates cleanly without consuming
      Optional<Long> validatedUser = service.validateResetToken(rawToken);
      assertTrue(validatedUser.isPresent());
      assertEquals(userId, validatedUser.get());

      // 5. Mismatched passwords reject without consuming token
      assertThrows(
          IllegalArgumentException.class,
          () ->
              service.resetPassword(
                  rawToken, newPassword, "Mismatch999", "https://inkspell.onrender.com"));
      assertTrue(service.validateResetToken(rawToken).isPresent());

      // 6. Valid password reset updates password, marks token used, invalidates reuse
      PasswordResetService.ResetResult resetRes =
          service.resetPassword(
              rawToken, newPassword, newPassword, "https://inkspell.onrender.com");
      assertTrue(resetRes.success());
      assertEquals(userId, resetRes.userId());

      var updatedUser = Sql.query("SELECT password_hash FROM users WHERE id = ?", userId);
      String updatedHash = String.valueOf(updatedUser.getFirst().get("password_hash"));
      assertFalse(Passwords.verify(oldPassword, updatedHash), "Old password must no longer work");
      assertTrue(Passwords.verify(newPassword, updatedHash), "New password must work");

      // 7. Reusing consumed token must fail
      assertTrue(service.validateResetToken(rawToken).isEmpty());
      PasswordResetService.ResetResult reuseRes =
          service.resetPassword(
              rawToken, "AnotherPass789", "AnotherPass789", "https://inkspell.onrender.com");
      assertFalse(reuseRes.success());
      assertTrue(reuseRes.tokenInvalid());

      // 8. Expired token must fail
      String expiredRaw = PasswordResetService.generateRawToken();
      String expiredHash = PasswordResetService.hashToken(expiredRaw);
      Sql.update(
          "INSERT INTO password_reset_tokens(user_id, token_hash, expires_at, used) VALUES(?, ?, ?, 0)",
          userId,
          expiredHash,
          Timestamp.from(Instant.now().minusSeconds(60)));
      assertTrue(service.validateResetToken(expiredRaw).isEmpty());
      PasswordResetService.ResetResult expiredRes =
          service.resetPassword(
              expiredRaw, "AnotherPass789", "AnotherPass789", "https://inkspell.onrender.com");
      assertFalse(expiredRes.success());
      assertTrue(expiredRes.tokenInvalid());
    } finally {
      if (userId > 0) {
        Sql.update("DELETE FROM users WHERE id = ?", userId);
      }
    }
  }

  private static boolean isUsed(Object val) {
    if (val instanceof Boolean b) return b;
    if (val instanceof Number n) return n.intValue() != 0;
    return "true".equalsIgnoreCase(String.valueOf(val));
  }
}
