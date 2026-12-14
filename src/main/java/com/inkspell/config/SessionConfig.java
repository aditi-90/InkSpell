package com.inkspell.config;

import com.inkspell.service.EmailService;
import com.inkspell.util.SessionRegistry;
import jakarta.servlet.*;
import jakarta.servlet.annotation.WebListener;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;

@WebListener
public class SessionConfig implements ServletContextListener, HttpSessionListener {
  @Override
  public void contextInitialized(ServletContextEvent event) {
    event.getServletContext().getSessionCookieConfig().setAttribute("SameSite", "Lax");
  }

  @Override
  public void contextDestroyed(ServletContextEvent event) {
    EmailService.shutdownExecutor();
  }

  @Override
  public void sessionDestroyed(HttpSessionEvent se) {
    SessionRegistry.unregister(se.getSession());
  }
}
