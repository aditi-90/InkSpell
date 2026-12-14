package com.inkspell.service;

import com.google.gson.*;
import com.inkspell.config.AppConfig;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reusable transactional email service backed by the Brevo HTTPS API.
 * Uses environment/AppConfig properties BREVO_API_KEY and EMAIL_FROM.
 */
public class EmailService {
  private static final String DEFAULT_BREVO_ENDPOINT = "https://api.brevo.com/v3/smtp/email";
  private static final Pattern ANGLE_EMAIL = Pattern.compile("^\\s*(.*?)\\s*<([^<>\\s]+@[^<>\\s]+)>\\s*$");
  private static final Pattern PLAIN_EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");

  private static final ExecutorService ASYNC_EXECUTOR =
      Executors.newFixedThreadPool(
          2,
          r -> {
            Thread t = new Thread(r, "inkspell-email-worker");
            t.setDaemon(true);
            return t;
          });

  public record EmailResult(boolean sent, String messageId, int statusCode, String errorMessage) {}

  private final HttpClient httpClient;
  private final String endpoint;
  private final Supplier<String> apiKeySupplier;
  private final Supplier<String> fromAddressSupplier;

  public EmailService() {
    this(
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
        DEFAULT_BREVO_ENDPOINT,
        () -> AppConfig.get("BREVO_API_KEY", ""),
        () -> AppConfig.get("EMAIL_FROM", ""));
  }

  public EmailService(
      HttpClient httpClient,
      String endpoint,
      Supplier<String> apiKeySupplier,
      Supplier<String> fromAddressSupplier) {
    this.httpClient = Objects.requireNonNull(httpClient);
    this.endpoint = Objects.requireNonNull(endpoint);
    this.apiKeySupplier = Objects.requireNonNull(apiKeySupplier);
    this.fromAddressSupplier = Objects.requireNonNull(fromAddressSupplier);
  }

  public static void shutdownExecutor() {
    ASYNC_EXECUTOR.shutdownNow();
  }

  public boolean isConfigured() {
    return isValidApiKey(apiKeySupplier.get()) && isValidFromAddress(fromAddressSupplier.get());
  }

  public EmailResult sendEmail(String to, String subject, String htmlBody, String textBody) {
    if (to == null || to.isBlank()) {
      return new EmailResult(false, null, 0, "Recipient email address is required.");
    }
    if (subject == null || subject.isBlank()) {
      return new EmailResult(false, null, 0, "Email subject is required.");
    }
    if ((htmlBody == null || htmlBody.isBlank()) && (textBody == null || textBody.isBlank())) {
      return new EmailResult(false, null, 0, "Email body content is required.");
    }

    String apiKey = safeTrim(apiKeySupplier.get());
    String fromAddress = safeTrim(fromAddressSupplier.get());
    SenderInfo sender = parseSender(fromAddress);
    if (!isValidApiKey(apiKey) || sender == null) {
      return new EmailResult(
          false,
          null,
          0,
          "Transactional email provider is not configured. Set BREVO_API_KEY and EMAIL_FROM.");
    }

    JsonObject payload = new JsonObject();
    JsonObject senderObj = new JsonObject();
    senderObj.addProperty("name", sender.name());
    senderObj.addProperty("email", sender.email());
    payload.add("sender", senderObj);

    JsonArray recipients = new JsonArray();
    JsonObject recipientObj = new JsonObject();
    recipientObj.addProperty("email", to.trim());
    recipients.add(recipientObj);
    payload.add("to", recipients);

    payload.addProperty("subject", subject.trim());
    if (htmlBody != null && !htmlBody.isBlank()) {
      payload.addProperty("htmlContent", htmlBody);
    }
    if (textBody != null && !textBody.isBlank()) {
      payload.addProperty("textContent", textBody);
    }

    try {
      HttpRequest request =
          HttpRequest.newBuilder(URI.create(endpoint))
              .timeout(Duration.ofSeconds(15))
              .header("api-key", apiKey)
              .header("Content-Type", "application/json")
              .header("Accept", "application/json")
              .header("User-Agent", "InkSpell/1.0")
              .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8))
              .build();

      HttpResponse<String> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      int status = response.statusCode();
      String body = response.body() != null ? response.body() : "";

      if (status >= 200 && status < 300) {
        String messageId = extractJsonField(body, "messageId");
        if (messageId == null || messageId.isBlank()) {
          return new EmailResult(
              false, null, status, "Email provider returned an unexpected response.");
        }
        return new EmailResult(true, messageId, status, null);
      }

      String providerMsg = extractJsonField(body, "message");
      if (providerMsg == null || providerMsg.isBlank()) {
        providerMsg = "Email provider rejected the request (HTTP " + status + ").";
      }
      return new EmailResult(false, null, status, providerMsg);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new EmailResult(false, null, 0, "Email delivery was interrupted.");
    } catch (IOException e) {
      return new EmailResult(false, null, 0, "Unable to reach email provider.");
    } catch (Exception e) {
      return new EmailResult(false, null, 0, "Unexpected email delivery failure.");
    }
  }

  public EmailResult sendPasswordResetEmail(
      String toEmail, String fullName, String resetLink, int expiryMinutes) {
    String displayName = (fullName == null || fullName.isBlank()) ? "Traveler" : fullName.trim();
    String safeName = escapeHtml(displayName);
    String safeLink = escapeHtml(resetLink);

    String subject = "Reset your InkSpell sanctuary password";
    String html =
        wrapLayout(
            "Renew Your Sanctuary Key",
            "Password Reset Request",
            "<p style=\"margin:0 0 16px;color:#e9dec9;font-size:16px;line-height:1.65;\">Greetings, "
                + safeName
                + ",</p>"
                + "<p style=\"margin:0 0 18px;color:#cfc4b1;font-size:15px;line-height:1.65;\">We received a request to reset the password for your <strong style=\"color:#d6ae63;\">InkSpell</strong> reading sanctuary. Click the button below to choose a new password:</p>"
                + "<table role=\"presentation\" cellspacing=\"0\" cellpadding=\"0\" border=\"0\" style=\"margin:26px auto;\"><tr><td align=\"center\" bgcolor=\"#d6ae63\" style=\"border-radius:8px;background:#d6ae63;\"><a href=\""
                + safeLink
                + "\" target=\"_blank\" style=\"display:inline-block;padding:14px 28px;font-family:Georgia,serif;font-size:17px;font-weight:bold;color:#17130c;text-decoration:none;border-radius:8px;\">Reset Password &rarr;</a></td></tr></table>"
                + "<p style=\"margin:0 0 14px;color:#e8c488;font-size:13px;line-height:1.6;\">&#9203; This reset link is single-use and will expire in <strong>"
                + expiryMinutes
                + " minutes</strong>.</p>"
                + "<div style=\"margin:18px 0;padding:14px 16px;background:#0e141e;border:1px solid #b8955738;border-radius:8px;\"><p style=\"margin:0 0 6px;color:#a79f91;font-size:12px;\">If the button does not work, copy and paste this link into your browser:</p><p style=\"margin:0;word-break:break-all;font-size:12px;color:#d6ae63;\"><a href=\""
                + safeLink
                + "\" style=\"color:#d6ae63;text-decoration:underline;\">"
                + safeLink
                + "</a></p></div>"
                + "<p style=\"margin:18px 0 0;padding-top:16px;border-top:1px solid #d6ae632a;color:#a79f91;font-size:13px;line-height:1.6;\">If you did not request a password reset, please ignore this email. Your existing password remains unchanged and secure.</p>");

    String text =
        "Greetings, "
            + displayName
            + ",\n\n"
            + "We received a request to reset the password for your InkSpell reading sanctuary.\n"
            + "Open the link below within "
            + expiryMinutes
            + " minutes to choose a new password (single-use):\n\n"
            + resetLink
            + "\n\n"
            + "If you did not request a password reset, please ignore this email. Your existing password remains unchanged.\n\n"
            + "— InkSpell Sanctuary";

    return sendEmail(toEmail, subject, html, text);
  }

  public EmailResult sendPasswordResetConfirmationEmail(
      String toEmail, String fullName, String appBaseUrl, boolean viaForgotFlow) {
    String displayName = (fullName == null || fullName.isBlank()) ? "Traveler" : fullName.trim();
    String safeName = escapeHtml(displayName);
    String base = normalizeBaseUrl(appBaseUrl);
    String loginUrl = base.isEmpty() ? "" : base + "/login";
    String forgotUrl = base.isEmpty() ? "" : base + "/forgot-password";
    String utcTime =
        ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'"));

    String subject = "Your InkSpell password was changed";
    String actionPhrase =
        viaForgotFlow
            ? "Your InkSpell password has been successfully reset."
            : "Your InkSpell account password was recently changed from your account settings.";

    StringBuilder bodyHtml = new StringBuilder();
    bodyHtml
        .append("<p style=\"margin:0 0 16px;color:#e9dec9;font-size:16px;line-height:1.65;\">Greetings, ")
        .append(safeName)
        .append(",</p>")
        .append("<p style=\"margin:0 0 16px;color:#cfc4b1;font-size:15px;line-height:1.65;\">")
        .append(escapeHtml(actionPhrase))
        .append("</p>")
        .append("<div style=\"margin:16px 0;padding:12px 16px;background:#263d3440;border:1px solid #3e6e52;border-radius:8px;color:#c7ebd3;font-size:13px;\"><strong>Security Notice:</strong> Change recorded at ")
        .append(escapeHtml(utcTime))
        .append(". Existing sessions have been signed out for your protection.</div>");

    if (!loginUrl.isEmpty()) {
      bodyHtml
          .append("<table role=\"presentation\" cellspacing=\"0\" cellpadding=\"0\" border=\"0\" style=\"margin:24px auto;\"><tr><td align=\"center\" bgcolor=\"#d6ae63\" style=\"border-radius:8px;background:#d6ae63;\"><a href=\"")
          .append(escapeHtml(loginUrl))
          .append("\" target=\"_blank\" style=\"display:inline-block;padding:13px 26px;font-family:Georgia,serif;font-size:16px;font-weight:bold;color:#17130c;text-decoration:none;border-radius:8px;\">Enter the Portal &rarr;</a></td></tr></table>");
    }

    bodyHtml.append(
        "<p style=\"margin:18px 0 0;padding-top:16px;border-top:1px solid #d6ae632a;color:#f2c4ae;font-size:13px;line-height:1.6;\">If you did not make this change, your account may be at risk. Please reset your password immediately");
    if (!forgotUrl.isEmpty()) {
      bodyHtml
          .append(" at <a href=\"")
          .append(escapeHtml(forgotUrl))
          .append("\" style=\"color:#d6ae63;text-decoration:underline;\">")
          .append(escapeHtml(forgotUrl))
          .append("</a>");
    }
    bodyHtml.append(".</p>");

    String html =
        wrapLayout("Sanctuary Security Notice", "Password Updated", bodyHtml.toString());

    String text =
        "Greetings, "
            + displayName
            + ",\n\n"
            + actionPhrase
            + "\nTime: "
            + utcTime
            + "\n\n"
            + (loginUrl.isEmpty() ? "" : "Sign in at: " + loginUrl + "\n\n")
            + "If you did not authorize this change, reset your password immediately"
            + (forgotUrl.isEmpty() ? "." : " at: " + forgotUrl)
            + "\n\n— InkSpell Sanctuary";

    return sendEmail(toEmail, subject, html, text);
  }

  public EmailResult sendWelcomeEmail(String toEmail, String fullName, String appBaseUrl) {
    String displayName = (fullName == null || fullName.isBlank()) ? "Traveler" : fullName.trim();
    String safeName = escapeHtml(displayName);
    String base = normalizeBaseUrl(appBaseUrl);
    String discoverUrl = base.isEmpty() ? "" : base + "/discover";

    String subject = "Welcome to InkSpell, your quiet sanctuary of stories";
    StringBuilder bodyHtml = new StringBuilder();
    bodyHtml
        .append("<p style=\"margin:0 0 16px;color:#e9dec9;font-size:16px;line-height:1.65;\">Welcome to the library, ")
        .append(safeName)
        .append(",</p>")
        .append("<p style=\"margin:0 0 16px;color:#cfc4b1;font-size:15px;line-height:1.65;\">Your reading sanctuary at <strong style=\"color:#d6ae63;\">InkSpell</strong> is now open. Curate your personal shelves, track your reading progress, and explore curated stories with the Enchanted Librarian.</p>");

    if (!discoverUrl.isEmpty()) {
      bodyHtml
          .append("<table role=\"presentation\" cellspacing=\"0\" cellpadding=\"0\" border=\"0\" style=\"margin:24px auto;\"><tr><td align=\"center\" bgcolor=\"#d6ae63\" style=\"border-radius:8px;background:#d6ae63;\"><a href=\"")
          .append(escapeHtml(discoverUrl))
          .append("\" target=\"_blank\" style=\"display:inline-block;padding:13px 26px;font-family:Georgia,serif;font-size:16px;font-weight:bold;color:#17130c;text-decoration:none;border-radius:8px;\">Explore the Sanctuary &rarr;</a></td></tr></table>");
    }

    bodyHtml.append(
        "<p style=\"margin:18px 0 0;padding-top:16px;border-top:1px solid #d6ae632a;color:#a79f91;font-size:13px;line-height:1.6;\">May every chapter bring you wonder. You received this message because an account was created with this email address.</p>");

    String html = wrapLayout("Your Sanctuary Awaits", "Welcome to InkSpell", bodyHtml.toString());
    String text =
        "Welcome to InkSpell, "
            + displayName
            + ",\n\n"
            + "Your reading sanctuary is now open. Start curating your collection and exploring stories.\n"
            + (discoverUrl.isEmpty() ? "" : "\nExplore stories: " + discoverUrl + "\n")
            + "\n— InkSpell Sanctuary";

    return sendEmail(toEmail, subject, html, text);
  }

  public void sendWelcomeEmailAsync(String toEmail, String fullName, String appBaseUrl) {
    if (!isConfigured()) return;
    submitAsync(() -> sendWelcomeEmail(toEmail, fullName, appBaseUrl));
  }

  public void sendPasswordChangedNotificationAsync(
      String toEmail, String fullName, String appBaseUrl, boolean viaForgotFlow) {
    if (!isConfigured()) return;
    submitAsync(
        () -> sendPasswordResetConfirmationEmail(toEmail, fullName, appBaseUrl, viaForgotFlow));
  }

  private void submitAsync(Runnable task) {
    try {
      ASYNC_EXECUTOR.submit(
          () -> {
            try {
              task.run();
            } catch (Exception ignored) {
              // Secondary notifications should never crash background workers
            }
          });
    } catch (RejectedExecutionException ignored) {
    }
  }

  private static String wrapLayout(String eyebrow, String heading, String innerHtml) {
    return "<!DOCTYPE html>"
        + "<html lang=\"en\"><head><meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\"><title>"
        + escapeHtml(heading)
        + "</title></head>"
        + "<body style=\"margin:0;padding:0;background-color:#101115;font-family:Inter,-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,sans-serif;color:#e9dec9;\">"
        + "<table role=\"presentation\" width=\"100%\" cellspacing=\"0\" cellpadding=\"0\" border=\"0\" style=\"background-color:#101115;padding:28px 14px;\">"
        + "<tr><td align=\"center\">"
        + "<table role=\"presentation\" width=\"100%\" cellspacing=\"0\" cellpadding=\"0\" border=\"0\" style=\"max-width:580px;background-color:#151b26;border:1px solid #b8955766;border-radius:18px;overflow:hidden;\">"
        + "<tr><td style=\"padding:28px 28px 18px;text-align:center;background:linear-gradient(145deg,#18243a,#121722);border-bottom:1px solid #d6ae6333;\">"
        + "<div style=\"font-family:Georgia,serif;font-size:24px;letter-spacing:5px;color:#d6ae63;font-weight:bold;text-transform:uppercase;\">INKSPELL</div>"
        + "<div style=\"margin-top:4px;font-size:10px;letter-spacing:2.5px;color:#b89557;text-transform:uppercase;\">"
        + escapeHtml(eyebrow)
        + "</div>"
        + "<h1 style=\"margin:16px 0 0;font-family:Georgia,serif;font-size:26px;font-weight:normal;color:#e9dec9;\">"
        + escapeHtml(heading)
        + "</h1>"
        + "</td></tr>"
        + "<tr><td style=\"padding:28px;\">"
        + innerHtml
        + "</td></tr>"
        + "<tr><td style=\"padding:16px 28px;text-align:center;background-color:#10141c;border-top:1px solid #d6ae632a;color:#8c8375;font-size:11px;line-height:1.5;\">"
        + "InkSpell &middot; Enchanted Reading Sanctuary"
        + "</td></tr>"
        + "</table>"
        + "</td></tr></table></body></html>";
  }

  static String escapeHtml(String input) {
    if (input == null) return "";
    StringBuilder sb = new StringBuilder(input.length());
    for (int i = 0; i < input.length(); i++) {
      char c = input.charAt(i);
      switch (c) {
        case '&' -> sb.append("&amp;");
        case '<' -> sb.append("&lt;");
        case '>' -> sb.append("&gt;");
        case '"' -> sb.append("&quot;");
        case '\'' -> sb.append("&#39;");
        default -> sb.append(c);
      }
    }
    return sb.toString();
  }

  private static String normalizeBaseUrl(String baseUrl) {
    if (baseUrl == null) return "";
    String trimmed = baseUrl.trim();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }

  private record SenderInfo(String name, String email) {}

  private static SenderInfo parseSender(String from) {
    String clean = safeTrim(from);
    if (clean.isEmpty()) return null;
    Matcher m = ANGLE_EMAIL.matcher(clean);
    String name = "InkSpell";
    String emailPart = clean;
    if (m.matches()) {
      String parsedName = safeTrim(m.group(1)).replaceAll("^\"|\"$", "");
      if (!parsedName.isEmpty()) {
        name = parsedName;
      }
      emailPart = safeTrim(m.group(2));
    }
    if (!PLAIN_EMAIL.matcher(emailPart).matches() || emailPart.endsWith("@yourdomain.com")) {
      return null;
    }
    return new SenderInfo(name, emailPart);
  }

  private static boolean isValidApiKey(String key) {
    String clean = safeTrim(key);
    return !clean.isEmpty()
        && !clean.equalsIgnoreCase("your_brevo_api_key_here")
        && !clean.startsWith("PASTE_");
  }

  private static boolean isValidFromAddress(String from) {
    return parseSender(from) != null;
  }

  private static String safeTrim(String s) {
    return s == null ? "" : s.trim();
  }

  private static String extractJsonField(String json, String fieldName) {
    try {
      JsonElement parsed = JsonParser.parseString(json);
      if (parsed.isJsonObject()) {
        JsonObject obj = parsed.getAsJsonObject();
        if (obj.has(fieldName) && !obj.get(fieldName).isJsonNull()) {
          return obj.get(fieldName).getAsString();
        }
      }
    } catch (Exception ignored) {
    }
    return null;
  }
}
