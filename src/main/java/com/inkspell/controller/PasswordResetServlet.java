package com.inkspell.controller;

import com.inkspell.config.AppConfig;
import com.inkspell.service.PasswordResetService;
import com.inkspell.service.Validation;
import com.inkspell.util.RateLimiter;
import jakarta.servlet.ServletException;
import jakarta.servlet.annotation.WebServlet;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Optional;

@WebServlet(urlPatterns = {"/forgot-password", "/reset-password"})
public class PasswordResetServlet extends HttpServlet {
  private final PasswordResetService resetService = new PasswordResetService();

  @Override
  protected void doGet(HttpServletRequest r, HttpServletResponse s)
      throws ServletException, IOException {
    String path = r.getServletPath();
    if ("/forgot-password".equals(path)) {
      r.getRequestDispatcher("/WEB-INF/views/forgot-password.jsp").forward(r, s);
      return;
    }

    if ("success".equals(r.getParameter("reset"))) {
      r.setAttribute("resetSuccess", true);
      r.getRequestDispatcher("/WEB-INF/views/reset-password.jsp").forward(r, s);
      return;
    }

    String token = r.getParameter("token");
    try {
      Optional<Long> userId = resetService.validateResetToken(token);
      if (userId.isPresent()) {
        r.setAttribute("tokenValid", true);
        r.setAttribute("token", token.trim());
      } else {
        r.setAttribute("tokenValid", false);
        r.setAttribute(
            "tokenError",
            "This password reset link is invalid, expired, or has already been used.");
      }
    } catch (SQLException e) {
      getServletContext()
          .log("Password reset token lookup failed; SQLState=" + e.getSQLState());
      r.setAttribute("tokenValid", false);
      r.setAttribute(
          "tokenError",
          "The sanctuary database is temporarily unavailable. Please try again later.");
      s.setStatus(503);
    }

    r.getRequestDispatcher("/WEB-INF/views/reset-password.jsp").forward(r, s);
  }

  @Override
  protected void doPost(HttpServletRequest r, HttpServletResponse s)
      throws ServletException, IOException {
    String path = r.getServletPath();
    if ("/forgot-password".equals(path)) {
      handleForgotPost(r, s);
      return;
    }
    handleResetPost(r, s);
  }

  private void handleForgotPost(HttpServletRequest r, HttpServletResponse s)
      throws ServletException, IOException {
    String rawEmail = r.getParameter("email");
    try {
      if (!RateLimiter.allow("forgot-ip:" + r.getRemoteAddr(), 10, 900_000L)) {
        s.setStatus(429);
        throw new IllegalArgumentException(
            "Too many password reset attempts. Please wait 15 minutes before trying again.");
      }
      String email = Validation.email(rawEmail);
      if (!RateLimiter.allow("forgot-email:" + email, 5, 900_000L)) {
        s.setStatus(429);
        throw new IllegalArgumentException(
            "Too many reset requests for that email address. Please wait 15 minutes and try again.");
      }

      PasswordResetService.RequestResult result =
          resetService.requestPasswordReset(email, resolveBaseUrl(r));
      if (result.success()) {
        r.setAttribute("success", result.message());
      } else {
        getServletContext()
            .log(
                "Password reset email delivery failed: "
                    + (result.internalError() != null ? result.internalError() : "unknown error"));
        s.setStatus(503);
        r.setAttribute("error", result.message());
        r.setAttribute("email", email);
      }
    } catch (IllegalArgumentException e) {
      if (s.getStatus() == 200) s.setStatus(400);
      r.setAttribute("error", e.getMessage());
      if (rawEmail != null) r.setAttribute("email", rawEmail.trim());
    } catch (SQLException e) {
      getServletContext().log("Forgot password DB failure; SQLState=" + e.getSQLState());
      s.setStatus(503);
      r.setAttribute(
          "error",
          "The reading room cannot connect to its database. Please try again shortly.");
      if (rawEmail != null) r.setAttribute("email", rawEmail.trim());
    }

    r.getRequestDispatcher("/WEB-INF/views/forgot-password.jsp").forward(r, s);
  }

  private void handleResetPost(HttpServletRequest r, HttpServletResponse s)
      throws ServletException, IOException {
    String token = r.getParameter("token");
    String password = r.getParameter("password");
    String confirmPassword = r.getParameter("confirmPassword");

    try {
      if (!RateLimiter.allow("reset-ip:" + r.getRemoteAddr(), 10, 900_000L)) {
        s.setStatus(429);
        r.setAttribute(
            "error", "Too many password reset attempts. Please wait 15 minutes before trying again.");
        r.setAttribute("tokenValid", resetService.validateResetToken(token).isPresent());
        if (token != null) r.setAttribute("token", token.trim());
        r.getRequestDispatcher("/WEB-INF/views/reset-password.jsp").forward(r, s);
        return;
      }

      PasswordResetService.ResetResult result =
          resetService.resetPassword(token, password, confirmPassword, resolveBaseUrl(r));
      if (result.success()) {
        HttpSession current = r.getSession(false);
        if (current != null) {
          try {
            current.invalidate();
          } catch (IllegalStateException ignored) {
          }
        }
        s.sendRedirect(r.getContextPath() + "/reset-password?reset=success");
        return;
      }

      s.setStatus(400);
      r.setAttribute("tokenValid", false);
      r.setAttribute("tokenError", result.message());
    } catch (IllegalArgumentException e) {
      s.setStatus(400);
      r.setAttribute("error", e.getMessage());
      try {
        boolean valid = resetService.validateResetToken(token).isPresent();
        r.setAttribute("tokenValid", valid);
        if (valid && token != null) {
          r.setAttribute("token", token.trim());
        } else if (!valid) {
          r.setAttribute(
              "tokenError",
              "This password reset link is invalid, expired, or has already been used.");
        }
      } catch (SQLException ex) {
        r.setAttribute("tokenValid", false);
      }
    } catch (SQLException e) {
      getServletContext().log("Password reset DB failure; SQLState=" + e.getSQLState());
      s.setStatus(503);
      r.setAttribute("tokenValid", false);
      r.setAttribute(
          "tokenError",
          "The sanctuary database is temporarily unavailable. Please try again later.");
    }

    r.getRequestDispatcher("/WEB-INF/views/reset-password.jsp").forward(r, s);
  }

  public static String resolveBaseUrl(HttpServletRequest r) {
    String configured = AppConfig.get("APP_BASE_URL", "").trim();
    String contextPath = r.getContextPath() != null ? r.getContextPath() : "";
    if (!configured.isEmpty()
        && !configured.contains("your-app")
        && !configured.contains("your-backend-service")
        && (configured.startsWith("https://") || configured.startsWith("http://"))) {
      String clean = stripTrailingSlash(configured);
      if (!contextPath.isEmpty() && !clean.endsWith(contextPath)) {
        return clean + contextPath;
      }
      return clean;
    }

    String proto = r.getHeader("X-Forwarded-Proto");
    String scheme =
        ("https".equalsIgnoreCase(proto) || "http".equalsIgnoreCase(proto))
            ? proto.toLowerCase(java.util.Locale.ROOT)
            : r.getScheme();

    String hostHeader = r.getHeader("X-Forwarded-Host");
    if (hostHeader == null || hostHeader.isBlank()) {
      hostHeader = r.getHeader("Host");
    } else if (hostHeader.contains(",")) {
      hostHeader = hostHeader.split(",")[0].trim();
    }

    String hostPort;
    if (hostHeader != null && hostHeader.trim().matches("^[a-zA-Z0-9.\\-]+(:[0-9]{1,5})?$")) {
      hostPort = hostHeader.trim();
    } else {
      int port = r.getServerPort();
      boolean defaultPort =
          ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
      hostPort = r.getServerName() + (defaultPort ? "" : ":" + port);
    }

    return scheme + "://" + hostPort + contextPath;
  }

  private static String stripTrailingSlash(String url) {
    String clean = url;
    while (clean.endsWith("/")) {
      clean = clean.substring(0, clean.length() - 1);
    }
    return clean;
  }
}
