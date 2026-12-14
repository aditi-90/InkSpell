package com.inkspell.service;

import com.inkspell.dao.Sql;
import com.inkspell.util.Database;
import com.inkspell.util.Passwords;
import com.inkspell.util.SessionRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.*;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Handles secure cryptographic password reset token creation, single-use validation,
 * password updates, and session invalidation.
 */
public class PasswordResetService {
  public static final int TOKEN_EXPIRY_MINUTES = 15;
  public static final String GENERIC_CONFIRMATION =
      "If an account with that email address exists in our sanctuary, we have sent a password reset"
          + " link. Please check your inbox and spam folder (the link expires in 15 minutes).";

  private static final SecureRandom SECURE_RANDOM = new SecureRandom();
  private static volatile boolean tableEnsured = false;

  public record RequestResult(boolean success, String message, String internalError) {}

  public record ResetResult(boolean success, long userId, String message, boolean tokenInvalid) {}

  private final EmailService emailService;

  public PasswordResetService() {
    this(new EmailService());
  }

  public PasswordResetService(EmailService emailService) {
    this.emailService = Objects.requireNonNull(emailService);
  }

  /**
   * Processes a forgot-password request: generates a single-use token (stored only as a SHA-256
   * hash), sends the email via Brevo, and returns a generic message that never reveals whether
   * an account exists unless the email provider itself fails or is unconfigured.
   */
  public RequestResult requestPasswordReset(String rawEmail, String appBaseUrl)
      throws SQLException {
    String email = Validation.email(rawEmail);
    ensureTableExists();

    if (!emailService.isConfigured()) {
      return new RequestResult(
          false,
          "Password reset emails are temporarily unavailable because the email service is not configured.",
          "BREVO_API_KEY or EMAIL_FROM missing");
    }

    var users =
        Sql.query(
            "SELECT id, full_name, email FROM users WHERE LOWER(email) = ? LIMIT 1", email);
    if (users.isEmpty()) {
      return new RequestResult(true, GENERIC_CONFIRMATION, null);
    }

    Map<String, Object> userRow = users.getFirst();
    long userId = ((Number) userRow.get("id")).longValue();
    String fullName = String.valueOf(userRow.get("full_name"));
    String userEmail = String.valueOf(userRow.get("email"));

    String rawToken = generateRawToken();
    String tokenHash = hashToken(rawToken);
    Instant now = Instant.now();
    Timestamp nowTs = Timestamp.from(now);
    Timestamp expiresTs = Timestamp.from(now.plus(TOKEN_EXPIRY_MINUTES, ChronoUnit.MINUTES));

    long tokenRowId;
    try (Connection c = Database.open()) {
      c.setAutoCommit(false);
      try {
        try (PreparedStatement invalidateOld =
            c.prepareStatement(
                "UPDATE password_reset_tokens SET used = 1, used_at = ? WHERE user_id = ? AND used = 0")) {
          invalidateOld.setTimestamp(1, nowTs);
          invalidateOld.setLong(2, userId);
          invalidateOld.executeUpdate();
        }

        try (PreparedStatement insertToken =
            c.prepareStatement(
                "INSERT INTO password_reset_tokens(user_id, token_hash, expires_at, used, created_at)"
                    + " VALUES(?, ?, ?, 0, ?)",
                Statement.RETURN_GENERATED_KEYS)) {
          insertToken.setLong(1, userId);
          insertToken.setString(2, tokenHash);
          insertToken.setTimestamp(3, expiresTs);
          insertToken.setTimestamp(4, nowTs);
          insertToken.executeUpdate();
          try (ResultSet keys = insertToken.getGeneratedKeys()) {
            if (!keys.next()) {
              throw new SQLException("Failed to obtain generated password reset token ID.");
            }
            tokenRowId = keys.getLong(1);
          }
        }
        c.commit();
      } catch (Exception e) {
        c.rollback();
        throw e;
      }
    }

    String cleanBase = normalizeBaseUrl(appBaseUrl);
    String resetUrl = cleanBase + "/reset-password?token=" + rawToken;

    EmailService.EmailResult emailResult =
        emailService.sendPasswordResetEmail(userEmail, fullName, resetUrl, TOKEN_EXPIRY_MINUTES);

    if (!emailResult.sent()) {
      // Mark the undelivered token as used so a broken delivery leaves no usable token behind
      try {
        Sql.update(
            "UPDATE password_reset_tokens SET used = 1, used_at = ? WHERE id = ?",
            Timestamp.from(Instant.now()),
            tokenRowId);
      } catch (SQLException ignored) {
      }
      return new RequestResult(
          false,
          "We could not deliver your password reset email right now. Please try again shortly.",
          "Brevo HTTP " + emailResult.statusCode() + ": " + emailResult.errorMessage());
    }

    return new RequestResult(true, GENERIC_CONFIRMATION, null);
  }

  /**
   * Validates whether a reset token is structurally valid, unused, and unexpired without consuming it.
   */
  public Optional<Long> validateResetToken(String rawToken) throws SQLException {
    if (!isPlausibleToken(rawToken)) {
      return Optional.empty();
    }
    ensureTableExists();
    String tokenHash = hashToken(rawToken.trim());
    var rows =
        Sql.query(
            "SELECT user_id, expires_at, used FROM password_reset_tokens WHERE token_hash = ? LIMIT 1",
            tokenHash);
    if (rows.isEmpty()) {
      return Optional.empty();
    }
    Map<String, Object> row = rows.getFirst();
    boolean used = toBoolean(row.get("used"));
    Timestamp expiresAt = (Timestamp) row.get("expires_at");
    if (used || expiresAt == null || !expiresAt.toInstant().isAfter(Instant.now())) {
      return Optional.empty();
    }
    return Optional.of(((Number) row.get("user_id")).longValue());
  }

  /**
   * Atomically validates and consumes a reset token, hashes the new password using InkSpell's
   * BCrypt helper, updates the user's credentials, invalidates active sessions, and sends a
   * confirmation email.
   */
  public ResetResult resetPassword(
      String rawToken, String newPassword, String confirmPassword, String appBaseUrl)
      throws SQLException {
    if (!isPlausibleToken(rawToken)) {
      return new ResetResult(
          false,
          0,
          "This password reset link is invalid, expired, or has already been used.",
          true);
    }

    String validatedPassword = Validation.password(newPassword);
    if (!Objects.equals(validatedPassword, confirmPassword)) {
      throw new IllegalArgumentException("Passwords do not match.");
    }

    ensureTableExists();
    String tokenHash = hashToken(rawToken.trim());
    Instant now = Instant.now();
    Timestamp nowTs = Timestamp.from(now);

    long userId;
    String userEmail;
    String fullName;

    try (Connection c = Database.open()) {
      c.setAutoCommit(false);
      try {
        Long tokenId = null;
        Long foundUserId = null;
        Timestamp expiresAt = null;
        boolean used = true;

        try (PreparedStatement lockToken =
            c.prepareStatement(
                "SELECT id, user_id, expires_at, used FROM password_reset_tokens WHERE token_hash = ? FOR UPDATE")) {
          lockToken.setString(1, tokenHash);
          try (ResultSet rs = lockToken.executeQuery()) {
            if (rs.next()) {
              tokenId = rs.getLong("id");
              foundUserId = rs.getLong("user_id");
              expiresAt = rs.getTimestamp("expires_at");
              used = rs.getBoolean("used");
            }
          }
        }

        if (tokenId == null
            || foundUserId == null
            || used
            || expiresAt == null
            || !expiresAt.toInstant().isAfter(now)) {
          c.rollback();
          return new ResetResult(
              false,
              0,
              "This password reset link is invalid, expired, or has already been used.",
              true);
        }

        userId = foundUserId;

        int marked;
        try (PreparedStatement consumeToken =
            c.prepareStatement(
                "UPDATE password_reset_tokens SET used = 1, used_at = ? WHERE id = ? AND used = 0")) {
          consumeToken.setTimestamp(1, nowTs);
          consumeToken.setLong(2, tokenId);
          marked = consumeToken.executeUpdate();
        }
        if (marked != 1) {
          c.rollback();
          return new ResetResult(
              false,
              0,
              "This password reset link has already been used.",
              true);
        }

        try (PreparedStatement expireSiblings =
            c.prepareStatement(
                "UPDATE password_reset_tokens SET used = 1, used_at = ? WHERE user_id = ? AND used = 0")) {
          expireSiblings.setTimestamp(1, nowTs);
          expireSiblings.setLong(2, userId);
          expireSiblings.executeUpdate();
        }

        String newHash = Passwords.hash(validatedPassword);
        int updatedUser;
        try (PreparedStatement updatePw =
            c.prepareStatement("UPDATE users SET password_hash = ? WHERE id = ?")) {
          updatePw.setString(1, newHash);
          updatePw.setLong(2, userId);
          updatedUser = updatePw.executeUpdate();
        }
        if (updatedUser != 1) {
          c.rollback();
          return new ResetResult(
              false,
              0,
              "The associated reader account could not be found.",
              true);
        }

        var userRows = Sql.query(c, "SELECT email, full_name FROM users WHERE id = ? LIMIT 1", userId);
        userEmail = userRows.isEmpty() ? null : String.valueOf(userRows.getFirst().get("email"));
        fullName = userRows.isEmpty() ? null : String.valueOf(userRows.getFirst().get("full_name"));

        c.commit();
      } catch (Exception e) {
        c.rollback();
        throw e;
      }
    }

    SessionRegistry.invalidateAllForUser(userId);

    if (userEmail != null && !userEmail.isBlank()) {
      emailService.sendPasswordChangedNotificationAsync(userEmail, fullName, appBaseUrl, true);
    }

    return new ResetResult(
        true,
        userId,
        "Your sanctuary key has been renewed. You may now log in with your new password.",
        false);
  }

  public static String generateRawToken() {
    byte[] bytes = new byte[32];
    SECURE_RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  public static String hashToken(String rawToken) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hashed = digest.digest(rawToken.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(hashed.length * 2);
      for (byte b : hashed) {
        hex.append(Character.forDigit((b >> 4) & 0xF, 16));
        hex.append(Character.forDigit(b & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 algorithm unavailable", e);
    }
  }

  private static boolean isPlausibleToken(String rawToken) {
    if (rawToken == null) return false;
    String trimmed = rawToken.trim();
    return trimmed.length() >= 20
        && trimmed.length() <= 128
        && trimmed.matches("^[A-Za-z0-9_\\-]+$");
  }

  private static boolean toBoolean(Object val) {
    if (val instanceof Boolean b) return b;
    if (val instanceof Number n) return n.intValue() != 0;
    return "true".equalsIgnoreCase(String.valueOf(val));
  }

  private static String normalizeBaseUrl(String baseUrl) {
    if (baseUrl == null) return "";
    String trimmed = baseUrl.trim();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }

  private static synchronized void ensureTableExists() throws SQLException {
    if (tableEnsured) return;
    try {
      Sql.query("SELECT 1 FROM password_reset_tokens LIMIT 1");
      tableEnsured = true;
      return;
    } catch (SQLException ignored) {
      // Table may not exist yet; attempt safe non-destructive creation
    }

    String ddl =
        "CREATE TABLE IF NOT EXISTS password_reset_tokens ("
            + "id BIGINT PRIMARY KEY AUTO_INCREMENT,"
            + "user_id BIGINT NOT NULL,"
            + "token_hash CHAR(64) NOT NULL,"
            + "expires_at TIMESTAMP NOT NULL,"
            + "used BOOLEAN NOT NULL DEFAULT 0,"
            + "used_at TIMESTAMP NULL DEFAULT NULL,"
            + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,"
            + "UNIQUE KEY uq_password_reset_token_hash (token_hash),"
            + "INDEX idx_password_reset_user_id (user_id),"
            + "INDEX idx_password_reset_expires_at (expires_at),"
            + "CONSTRAINT fk_password_reset_user FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
            + ")";
    Sql.update(ddl);
    tableEnsured = true;
  }
}
