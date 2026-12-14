<%@ page pageEncoding="UTF-8" %>
<%@ include file="../includes/header.jspf" %>
<section class="auth-wrap">
  <div class="auth-ornament"><svg><use href="#i-book"/></svg></div>
  <p class="eyebrow">SANCTUARY KEY RENEWAL</p>
  <h1>
    <c:choose>
      <c:when test="${resetSuccess}">Your key has been renewed.</c:when>
      <c:when test="${tokenValid}">Choose a new password.</c:when>
      <c:otherwise>This reset doorway is closed.</c:otherwise>
    </c:choose>
  </h1>
  <p class="subtitle">
    <c:choose>
      <c:when test="${resetSuccess}">All previous sessions have been signed out for your protection.</c:when>
      <c:when test="${tokenValid}">Forge a strong new key to protect your private library.</c:when>
      <c:otherwise>Reset links are single-use and valid for 15 minutes.</c:otherwise>
    </c:choose>
  </p>

  <c:choose>
    <c:when test="${resetSuccess}">
      <div class="panel auth-form">
        <div class="alert success" role="status">
          <p>Your sanctuary key has been updated. Please sign in with your new password.</p>
        </div>
        <a class="button full" href="${pageContext.request.contextPath}/login">Enter the portal →</a>
      </div>
    </c:when>

    <c:when test="${tokenValid}">
      <form class="panel auth-form" method="post" action="${pageContext.request.contextPath}/reset-password">
        <input type="hidden" name="csrf" value="${sessionScope.csrf}">
        <input type="hidden" name="token" value="${fn:escapeXml(token)}">
        <c:if test="${not empty error}">
          <p class="alert" role="alert"><c:out value="${error}"/></p>
        </c:if>
        <label>New password
          <input type="password" name="password" autocomplete="new-password" required minlength="8" maxlength="72">
        </label>
        <p class="help">At least 8 characters, including a letter and a number. Maximum 72 UTF-8 bytes.</p>
        <label>Confirm new password
          <input type="password" name="confirmPassword" autocomplete="new-password" required minlength="8" maxlength="72">
        </label>
        <button class="button full">Update password →</button>
        <p class="form-bottom"><a href="${pageContext.request.contextPath}/login">Return to the portal</a></p>
      </form>
    </c:when>

    <c:otherwise>
      <div class="panel auth-form">
        <p class="alert" role="alert">
          <c:out value="${not empty tokenError ? tokenError : 'This password reset link is invalid, expired, or has already been used.'}"/>
        </p>
        <a class="button full" href="${pageContext.request.contextPath}/forgot-password">Request a new reset link →</a>
        <p class="form-bottom"><a href="${pageContext.request.contextPath}/login">Return to the portal</a></p>
      </div>
    </c:otherwise>
  </c:choose>
</section>
<%@ include file="../includes/footer.jspf" %>
