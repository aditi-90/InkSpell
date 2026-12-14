<%@ page pageEncoding="UTF-8" %>
<%@ include file="../includes/header.jspf" %>
<section class="auth-wrap">
  <div class="auth-ornament"><svg><use href="#i-book"/></svg></div>
  <p class="eyebrow">RESTORE YOUR ACCESS</p>
  <h1>Lost your sanctuary key?</h1>
  <p class="subtitle">Enter your registered email address and we will send a single-use reset link.</p>
  <form class="panel auth-form" method="post" action="${pageContext.request.contextPath}/forgot-password">
    <input type="hidden" name="csrf" value="${sessionScope.csrf}">
    <c:if test="${not empty error}">
      <p class="alert" role="alert"><c:out value="${error}"/></p>
    </c:if>
    <c:if test="${not empty success}">
      <div class="alert success" role="status">
        <p><c:out value="${success}"/></p>
      </div>
    </c:if>
    <label>Email address
      <input type="email" name="email" autocomplete="email" required maxlength="254" value="${fn:escapeXml(email)}">
    </label>
    <p class="help">For your protection, reset links expire automatically after 15 minutes.</p>
    <button class="button full">Send reset link →</button>
    <p class="form-bottom">Remembered your key? <a href="${pageContext.request.contextPath}/login">Return to the portal</a></p>
  </form>
</section>
<%@ include file="../includes/footer.jspf" %>
