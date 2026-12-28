package com.noesis;


import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

class ApiRouter extends GatewayFeature {
  protected void handle(HttpExchange ex) throws IOException {
    try {
      addCors(ex);
      if ("OPTIONS".equalsIgnoreCase(ex.getRequestMethod())) {
        send(ex, 204, null);
        return;
      }

      String method = ex.getRequestMethod().toUpperCase(Locale.ROOT);
      String path = ex.getRequestURI().getPath();
      Map<String, String> query = query(ex.getRequestURI());

      if (method.equals("GET") && path.startsWith("/playwright-trace/")) {
        traceViewer(ex, path.substring("/playwright-trace/".length()));
        return;
      }

      if (method.equals("POST") && path.equals("/api/auth/login")) {
        ensureUserSetup();
        login(ex);
        return;
      }
      if (method.equals("POST") && path.equals("/api/auth/forgot-password")) {
        requestSetup(ex);
        return;
      }
      if (method.equals("POST") && path.equals("/api/auth/complete-setup")) {
        completeSetup(ex);
        return;
      }

      if (method.equals("GET") && path.equals("/api/gateway/public")) { gatewayPublic(ex); return; }

      Auth auth = auth(ex);
      if (auth == null) return;

      boolean testAutomationApi = path.startsWith("/api/scripts")
          || path.startsWith("/api/suites")
          || path.startsWith("/api/execution");
      if (testAutomationApi) {
        if (auth.platform != null && !auth.platform.isBlank() && !"test-automation".equals(auth.platform))
          throw new ApiException(403, "This session is scoped to a different workspace.");
        if (!hasPlatformAccess(auth.userId, "test-automation", str(auth.environment)))
          throw new ApiException(403, "You do not have access to Test Automation.");
        auth = auth.withRole(applicationRole(auth.userId, "test-automation"));
      }

      if (path.equals("/api/auth/me") && method.equals("GET")) me(ex, auth);
      else if (path.equals("/api/gateway") && method.equals("GET")) gateway(ex, auth);
      else if (path.equals("/api/gateway/preferences") && method.equals("PUT")) gatewayPreferences(ex, auth);
      else if (path.equals("/api/gateway/switch") && method.equals("POST")) switchGatewayContext(ex, auth);
      else if (path.equals("/api/gateway/access-requests") && method.equals("GET")) accessRequests(ex, auth);
      else if (path.equals("/api/gateway/access-requests") && method.equals("POST")) createAccessRequest(ex, auth);
      else if (match(path, "/api/gateway/access-requests/(\\d+)") && method.equals("PUT")) reviewAccessRequest(ex, auth, id(path));
      else if (path.equals("/api/gateway/admin") && method.equals("GET")) gatewayAdmin(ex, auth);
      else if (path.equals("/api/gateway/platforms") && method.equals("PUT")) updatePlatform(ex, auth);
      else if (path.equals("/api/gateway/announcements") && method.equals("POST")) createAnnouncement(ex, auth);
      else if (path.equals("/api/gateway/templates") && method.equals("POST")) createAccessTemplate(ex, auth);
      else if (path.equals("/api/auth/renew") && method.equals("POST")) renew(ex, auth);
      else if (path.equals("/api/auth/change-password") && method.equals("PUT")) changePassword(ex, auth);
      else if (path.equals("/api/auth/mfa/setup") && method.equals("POST")) mfaSetup(ex, auth);
      else if (path.equals("/api/auth/mfa/enable") && method.equals("POST")) mfaEnable(ex, auth);
      else if (path.equals("/api/auth/mfa/disable") && method.equals("POST")) mfaDisable(ex, auth);
      else if (path.equals("/api/auth/profile") && method.equals("PUT")) profile(ex, auth);
      else if (path.equals("/api/users") && method.equals("GET")) users(ex, auth);
      else if (path.equals("/api/users") && method.equals("POST")) createUser(ex, auth);
      else if (match(path, "/api/users/(\\d+)") && method.equals("PUT")) updateUser(ex, auth, id(path));
      else if (match(path, "/api/users/(\\d+)/lock") && method.equals("PUT")) lockUser(ex, auth, id(path));
      else if (match(path, "/api/users/(\\d+)/history") && method.equals("GET")) userHistory(ex, auth, id(path));
      else if (match(path, "/api/users/(\\d+)/invite") && method.equals("POST")) inviteUser(ex, auth, id(path));
      else if (match(path, "/api/users/(\\d+)") && method.equals("DELETE")) deleteUser(ex, auth, id(path));
      else if (path.equals("/api/scripts") && method.equals("GET")) scripts(ex, auth, query);
      else if (path.equals("/api/scripts/targets") && method.equals("GET")) targets(ex);
      else if (path.equals("/api/scripts/categories") && method.equals("GET")) categories(ex, auth);
      else if (path.equals("/api/scripts/delete-multiple") && method.equals("POST")) deleteScripts(ex, auth);
      else if (path.equals("/api/scripts/sync") && method.equals("POST")) syncScripts(ex, auth);
      else if (path.equals("/api/scripts/import") && method.equals("POST")) importScript(ex, auth);
      else if (path.equals("/api/scripts/assignments") && method.equals("GET")) assignments(ex, auth);
      else if (match(path, "/api/scripts/assignments/(\\d+)") && method.equals("GET")) userAssignments(ex, auth, lastId(path));
      else if (match(path, "/api/scripts/assignments/(\\d+)") && method.equals("PUT")) updateAssignments(ex, auth, lastId(path));
      else if (match(path, "/api/scripts/(\\d+)/dependencies") && method.equals("PUT")) updateScriptDependencies(ex, auth, id(path));
      else if (match(path, "/api/scripts/(\\d+)/configuration") && method.equals("GET")) scriptConfiguration(ex, auth, id(path));
      else if (match(path, "/api/scripts/(\\d+)/configuration/file-content") && method.equals("GET")) fileContent(ex, auth, id(path), query);
      else if (match(path, "/api/scripts/(\\d+)/configuration/file") && method.equals("PUT")) updateFile(ex, auth, id(path));
      else if (match(path, "/api/scripts/(\\d+)/configuration/validate") && method.equals("POST")) validateScenario(ex, auth, id(path));
      else if (match(path, "/api/scripts/(\\d+)/configuration/changes") && method.equals("GET")) configurationChanges(ex, auth, id(path), query);
      else if (match(path, "/api/scripts/(\\d+)/configuration/changes/(\\d+)") && method.equals("GET")) configurationChange(ex, auth, id(path), lastId(path));
      else if (match(path, "/api/scripts/(\\d+)/configuration/attachment") && method.equals("GET")) attachment(ex, auth, id(path), query);
      else if (match(path, "/api/scripts/(\\d+)") && method.equals("GET")) script(ex, auth, id(path));
      else if (match(path, "/api/scripts/(\\d+)") && method.equals("PUT")) updateScript(ex, auth, id(path));
      else if (match(path, "/api/scripts/(\\d+)") && method.equals("DELETE")) deleteScript(ex, auth, id(path));
      else if (path.equals("/api/suites") && method.equals("GET")) suites(ex, auth);
      else if (path.equals("/api/suites") && method.equals("POST")) createSuite(ex, auth);
      else if (path.equals("/api/suites/audit") && method.equals("GET")) suiteAudit(ex, query);
      else if (match(path, "/api/suites/(\\d+)") && method.equals("GET")) suite(ex, auth, id(path));
      else if (match(path, "/api/suites/(\\d+)") && method.equals("PUT")) updateSuite(ex, auth, id(path));
      else if (match(path, "/api/suites/(\\d+)/duplicate") && method.equals("POST")) duplicateSuite(ex, auth, id(path));
      else if (match(path, "/api/suites/(\\d+)") && method.equals("DELETE")) deleteSuite(ex, auth, id(path));
      else if (path.equals("/api/execution/run") && method.equals("POST")) run(ex, auth);
      else if (path.equals("/api/execution/environment-check") && method.equals("POST")) checkEnvironment(ex, auth);
      else if (match(path, "/api/execution/stop/(\\d+)") && method.equals("POST")) stopRun(ex, auth, lastId(path));
      else if (match(path, "/api/execution/pause/(\\d+)") && method.equals("POST")) pauseRun(ex, auth, lastId(path));
      else if (match(path, "/api/execution/resume/(\\d+)") && method.equals("POST")) resumeRun(ex, auth, lastId(path));
      else if (match(path, "/api/execution/rebuild/(\\d+)") && method.equals("POST")) rebuildRun(ex, auth, lastId(path));
      else if (path.equals("/api/execution/runs") && method.equals("GET")) runs(ex, auth, query);
      else if (match(path, "/api/execution/runs/(\\d+)") && method.equals("GET")) runDetails(ex, auth, lastId(path));
      else if (match(path, "/api/execution/runs/(\\d+)/retry") && method.equals("GET")) previewRetry(ex, auth, id(path));
      else if (match(path, "/api/execution/runs/(\\d+)/retry") && method.equals("POST")) retryFailed(ex, auth, id(path));
      else if (path.equals("/api/execution/stats") && method.equals("GET")) stats(ex, auth);
      else if (match(path, "/api/execution/logs/(\\d+)") && method.equals("GET")) executionLogs(ex, auth, lastId(path), query);
      else if (path.equals("/api/execution/options") && method.equals("GET")) executionOptions(ex, auth);
      else if (match(path, "/api/execution/runs/(\\d+)/artifacts") && method.equals("GET")) artifacts(ex, auth, lastId(path));
      else if (match(path, "/api/execution/artifacts/(\\d+)/download") && method.equals("GET")) artifactDownload(ex, auth, id(path));
      else if (match(path, "/api/execution/artifacts/(\\d+)/trace-view") && method.equals("POST")) openTrace(ex, auth, id(path));
      else if (match(path, "/api/execution/runs/(\\d+)/artifacts/mail") && method.equals("POST")) mailArtifacts(ex, auth);
      else if (path.equals("/api/execution/schedule") && method.equals("POST")) createSchedule(ex, auth);
      else if (path.equals("/api/execution/schedules") && method.equals("GET")) schedules(ex, auth);
      else if (match(path, "/api/execution/schedules/(\\d+)") && method.equals("PUT")) updateSchedule(ex, auth, lastId(path));
      else if (match(path, "/api/execution/schedules/(\\d+)") && method.equals("DELETE")) deleteSchedule(ex, auth, lastId(path));
      else if (path.equals("/api/notifications") && method.equals("GET")) notifications(ex, auth, query);
      else if (path.equals("/api/notifications") && method.equals("POST")) createNotification(ex, auth);
      else if (path.equals("/api/notifications/read") && method.equals("PUT")) readNotifications(ex, auth);
      else if (path.equals("/api/notifications/mark-read") && method.equals("POST")) markNotifications(ex, auth);
      else if (path.equals("/api/notifications/delete-multiple") && method.equals("POST")) deleteNotifications(ex, auth);
      else if (match(path, "/api/notifications/(\\d+)/read") && method.equals("PUT")) readNotification(ex, auth, lastId(path));
      else if (match(path, "/api/notifications/(\\d+)") && method.equals("DELETE")) deleteNotification(ex, auth, lastId(path));
      else if (path.equals("/api/notifications") && method.equals("DELETE")) clearNotifications(ex, auth);
      else send(ex, 404, error("API endpoint not found."));
    } catch (PreflightRejected validation) {
      send(ex, validation.status, Map.of("error", validation.getMessage(), "issues", validation.issues));
    } catch (ApiException api) {
      send(ex, api.status, api.reason.isEmpty() ? error(api.getMessage()) : Map.of("error", api.getMessage(), "reason", api.reason));
    } catch (Exception err) {
      err.printStackTrace();
      send(ex, 500, error(err.getMessage() == null ? "Internal server error." : err.getMessage()));
    }
  }

}
