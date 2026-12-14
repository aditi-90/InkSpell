package com.inkspell.util;

import jakarta.servlet.http.HttpSession;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks active authenticated HTTP sessions by user ID so all existing sessions can be
 * invalidated immediately after a password reset or password change.
 */
public final class SessionRegistry {
  private static final ConcurrentHashMap<Long, Set<HttpSession>> USER_SESSIONS =
      new ConcurrentHashMap<>();

  private SessionRegistry() {}

  public static void register(long userId, HttpSession session) {
    if (userId <= 0 || session == null) return;
    Set<HttpSession> sessions =
        USER_SESSIONS.computeIfAbsent(userId, k -> ConcurrentHashMap.newKeySet());
    pruneInvalid(sessions);
    sessions.add(session);
  }

  public static void unregister(HttpSession session) {
    if (session == null) return;
    for (Set<HttpSession> sessions : USER_SESSIONS.values()) {
      sessions.remove(session);
    }
  }

  public static void invalidateAllForUser(long userId) {
    if (userId <= 0) return;
    Set<HttpSession> sessions = USER_SESSIONS.remove(userId);
    if (sessions == null) return;
    for (HttpSession session : new ArrayList<>(sessions)) {
      safeInvalidate(session);
    }
  }

  public static void invalidateOtherSessions(long userId, String keepSessionId) {
    if (userId <= 0) return;
    Set<HttpSession> sessions = USER_SESSIONS.get(userId);
    if (sessions == null) return;
    for (HttpSession session : new ArrayList<>(sessions)) {
      try {
        if (!Objects.equals(session.getId(), keepSessionId)) {
          sessions.remove(session);
          safeInvalidate(session);
        }
      } catch (IllegalStateException e) {
        sessions.remove(session);
      }
    }
  }

  private static void pruneInvalid(Set<HttpSession> sessions) {
    sessions.removeIf(
        s -> {
          try {
            s.getCreationTime();
            return false;
          } catch (IllegalStateException e) {
            return true;
          }
        });
  }

  private static void safeInvalidate(HttpSession session) {
    try {
      session.invalidate();
    } catch (IllegalStateException ignored) {
      // Session was already invalidated
    }
  }
}
