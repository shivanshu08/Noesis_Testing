package com.noesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the real API, scheduler and run queue against a dedicated PostgreSQL database and a stand-in Playwright checkout.
 * Set NOESIS_TEST_DB to the name of an empty database that ends in "_test". Its tables are dropped first.
 */
@EnabledIfEnvironmentVariable(named = "NOESIS_TEST_DB", matches = "\\w+_test")
class ApiIntegrationTest {
  private static final HttpClient HTTP = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
  private static NoesisTestingApplication app;
  private static String base;
  private static String admin;
  private static int users;
  private static MailServer mailServer;
  private static final String LOGIN = "{\"login\":{\"user\":\"old-user\",\"country\":\"IN\"}}";
  private static final String STEPPED = """
      {"dataFiles":["login.json"],"steps":[{"name":"first","waitMs":1200,"say":"${login.user}"},
      {"name":"second","waitMs":100,"say":"${login.user} original"},{"name":"third","say":"${login.user} end"}]}
      """;

  @TempDir static Path temporary;

  @BeforeAll static void start() throws Exception {
    int port;
    try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
    Path checkout = checkout();
    Map.of("DB_NAME", System.getenv("NOESIS_TEST_DB"), "PORT", String.valueOf(port), "NOESIS_MASTER_PASSWORD", "Password1",
        "SCHEMA_PATH", "../database/schema.sql", "PLAYWRIGHT_AUTOMATION_PATH", checkout.toString(),
        "PLAYWRIGHT_REPORTS_PATH", temporary.resolve("reports").toString(), "EXECUTION_QUEUE_LIMIT", "2").forEach(System::setProperty);
    mailServer = new MailServer();
    Map.of("MAIL_ENABLED", "false", "SMTP_HOST", "127.0.0.1", "SMTP_PORT", String.valueOf(mailServer.port()), "SMTP_USER", "manager@example.test",
        "SMTP_PASSWORD", "unused", "MAIL_FROM", "Manager <manager@example.test>").forEach(System::setProperty);
    app = new NoesisTestingApplication();
    app.db.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public");
    app.start();
    app.synchronizePlaywrightCatalog();
    base = "http://127.0.0.1:" + port + "/api";
    admin = login("shivanshu_dev").path("token").asText();
  }

  @AfterAll static void stop() { if (app != null) app.stop(); }

  /** Stops what a failed test left behind, so that it cannot fail the tests after it. */
  @AfterEach void endRuns() throws Exception {
    for (var run : app.db.rows("SELECT id FROM execution_runs WHERE status='paused'")) call("POST", "/execution/stop/" + run.get("id"), admin, Map.of());
    waitForRuns();
  }

  private static void waitForRuns() throws Exception {
    for (int i = 0; i < 200 && count("SELECT count(*)::int AS n FROM execution_runs WHERE status IN ('queued','running','paused')") > 0; i++) Thread.sleep(50);
  }

  // ---- Access

  @Test void approvingARequestGrantsAccessAndTellsBothPeople() throws Exception {
    var viewer = user("viewer", null);
    var request = Map.of("platformId", "csd-studio", "requestedRole", "tester", "environments", List.of("uat"), "justification", "Needed for the release", "temporaryUntil", "2099-01-01T10:00");
    int id = ok(call("POST", "/gateway/access-requests", viewer.token, request), 201).path("id").asInt();
    assertEquals(409, call("POST", "/gateway/access-requests", viewer.token, request).statusCode());
    assertTrue(titles(admin).contains("Access request waiting"));

    ok(call("PUT", "/gateway/access-requests/" + id, admin, Map.of("status", "approved")), 200);
    ok(call("POST", "/gateway/switch", viewer.token, Map.of("platform", "csd-studio", "environment", "uat")), 200);
    assertEquals(403, call("POST", "/gateway/switch", viewer.token, Map.of("platform", "csd-studio", "environment", "production")).statusCode());
    assertTrue(titles(viewer.token).contains("Access request approved"));
    assertEquals(409, call("PUT", "/gateway/access-requests/" + id, admin, Map.of("status", "rejected")).statusCode());
  }

  @Test void invalidAccessRequestsAreRefused() throws Exception {
    var viewer = user("viewer", null);
    assertEquals(400, call("POST", "/gateway/access-requests", viewer.token,
        Map.of("platformId", "csd-studio", "requestedRole", "owner", "justification", "Needed for the release")).statusCode());
  }

  @Test void applicationRoleDecidesWhatAPersonCanDoInTestAutomation() throws Exception {
    var promoted = user("viewer", "tester");
    assertEquals("tester", promoted.login.path("user").path("role").asText());
    assertEquals("viewer", promoted.login.path("user").path("accountRole").asText());
    assign(promoted, "quick");
    ok(call("POST", "/execution/run", promoted.token, Map.of("scriptIds", List.of(script("quick")))), 201);
    assertTrue(ok(call("GET", "/scripts/assignments", admin, null), 200).findValuesAsText("username").contains(promoted.name));

    var restricted = user("admin", "viewer");
    assertEquals(403, call("POST", "/execution/run", restricted.token, Map.of("scriptIds", List.of(script("quick")))).statusCode());
    ok(call("GET", "/users", restricted.token, null), 200);
  }

  @Test void applicationAdministratorsCannotManageAccounts() throws Exception {
    var appAdmin = user("viewer", "admin");
    ok(call("POST", "/scripts/sync", appAdmin.token, Map.of()), 200);
    assertEquals(403, call("GET", "/users", appAdmin.token, null).statusCode());
  }

  @Test void testersOnlySeeRunsWithTheirScenarios() throws Exception {
    int run = run(admin, "quick");
    var tester = user("tester", null);
    for (String path : List.of("/execution/runs/", "/execution/logs/"))
      assertEquals(403, call("GET", path + run, tester.token, null).statusCode());
    assertEquals(403, call("GET", "/execution/runs/" + run + "/artifacts", tester.token, null).statusCode());
    assign(tester, "quick");
    ok(call("GET", "/execution/logs/" + run, tester.token, null), 200);
  }

  @Test void peopleManageOnlyTheirOwnNotifications() throws Exception {
    var owner = user("tester", null);
    var other = user("tester", null);
    int id = ok(call("POST", "/notifications", owner.token, notification(null)), 200).path("id").asInt();
    ok(call("DELETE", "/notifications/" + id, other.token, null), 200);
    ok(call("POST", "/notifications/delete-multiple", other.token, Map.of("ids", List.of(id))), 200);
    assertEquals(1, titles(owner.token).size());
    assertEquals(403, call("POST", "/notifications", other.token, notification(owner.id)).statusCode());
    ok(call("POST", "/notifications/delete-multiple", owner.token, Map.of("ids", List.of(id))), 200);
    assertTrue(titles(owner.token).isEmpty());
  }

  // ---- Queue

  @Test void runsWaitInOrderAndReportTheResult() throws Exception {
    var tester = user("tester", null);
    assign(tester, "quick", "slow", "failing");
    int first = run(tester.token, "slow");
    var second = ok(call("POST", "/execution/run", tester.token, Map.of("scriptIds", List.of(script("failing")), "suiteName", "Second")), 201);
    int third = run(tester.token, "quick");
    assertEquals(1, second.path("queuePosition").asInt());
    var waiting = ok(call("GET", "/execution/runs/" + third, tester.token, null), 200);
    assertEquals("queued", waiting.path("status").asText());
    assertEquals(2, waiting.path("queuePosition").asInt());
    assertTrue(waiting.path("startedAt").isNull());
    assertEquals(409, call("POST", "/execution/run", tester.token, Map.of("scriptIds", List.of(script("quick")))).statusCode());

    waitForRuns();
    assertEquals("passed", status(first));
    assertEquals("failed", status(second.path("runId").asInt()));
    assertEquals("passed", status(third));
    assertEquals(0, count("SELECT count(*)::int AS n FROM execution_runs a JOIN execution_runs b ON b.id>a.id AND b.started_at<a.completed_at WHERE a.id>=" + first));
    var titles = titles(tester.token);
    assertEquals(2, titles.stream().filter("Execution Passed"::equals).count());
    assertEquals(1, titles.stream().filter("Execution Failed"::equals).count());
  }

  @Test void aWaitingRunCanBeCancelledWithoutStoppingTheActiveOne() throws Exception {
    int active = run(admin, "slow");
    int waiting = run(admin, "quick");
    assertEquals(409, call("POST", "/execution/pause/" + waiting, admin, Map.of()).statusCode());
    ok(call("POST", "/execution/stop/" + waiting, admin, Map.of()), 200);
    assertEquals("stopped", status(waiting));
    assertEquals("running", status(active));
    waitForRuns();
    assertEquals("passed", status(active));
    assertEquals("stopped", status(waiting));
  }

  @Test void stoppingTheActiveRunStartsTheNextOne() throws Exception {
    int active = run(admin, "slow");
    int waiting = run(admin, "quick");
    ok(call("POST", "/execution/stop/" + active, admin, Map.of()), 200);
    waitForRuns();
    assertEquals("stopped", status(active));
    assertEquals("passed", status(waiting));
  }

  // ---- Parallel scripts

  @Test void independentScriptsOverlapAndADependentScriptWaits() throws Exception {
    app.db.update("INSERT INTO script_dependencies(script_id,dependency_script_id) VALUES(?,?)", script("dependent"), script("slow"));
    try {
      int run = runParallel(admin, 3, "slow", "stepped", "dependent");
      waitUntil(() -> lanes(run).size() == 2);
      assertEquals(List.of("1", "2"), lanes(run).findValuesAsText("browser"));
      waitForRuns();
      assertEquals("passed", status(run));
      assertTrue(result(run, "stepped").path("startedAt").asText().compareTo(result(run, "slow").path("completedAt").asText()) < 0);
      assertTrue(result(run, "dependent").path("startedAt").asText().compareTo(result(run, "slow").path("completedAt").asText()) >= 0);
    } finally { app.db.update("DELETE FROM script_dependencies"); }
  }

  @Test void parallelBrowsersStayWithinTheServerLimit() throws Exception {
    int run = runParallel(admin, 99, "quick", "dependent");
    assertEquals(2, details(run).path("runMetadata").path("parallel").asInt());
    assertEquals(4, ok(call("GET", "/execution/options", admin, null), 200).path("maxParallel").asInt());
  }

  @Test void stoppingOneScriptLeavesTheOthersRunning() throws Exception {
    int run = runParallel(admin, 2, "slow", "stepped");
    waitUntil(() -> output(run).contains("Starting Playwright scenario yaml-tests/scenarios/slow.yaml"));
    ok(call("POST", "/execution/stop/" + run, admin, Map.of("scriptId", script("slow"))), 200);
    waitForRuns();
    assertEquals("skipped", result(run, "slow").path("status").asText());
    assertEquals("passed", result(run, "stepped").path("status").asText());
    assertEquals("stopped", status(run));
  }

  @Test void pausingTheRunHoldsBackTheNextScript() throws Exception {
    int run = run(admin, "stepped", "quick");
    waitUntil(() -> lanes(run).path(0).path("pauseSupported").asBoolean());
    ok(call("POST", "/execution/pause/" + run, admin, Map.of()), 200);
    waitUntil(() -> "paused".equals(status(run)));
    assertEquals("queued", result(run, "quick").path("status").asText());
    ok(call("POST", "/execution/resume/" + run, admin, Map.of()), 200);
    waitForRuns();
    assertEquals("passed", status(run));
  }

  // ---- Pause, edit and continue

  @Test void aPausedScriptContinuesWithTheEditedYamlAndJson() throws Exception {
    int run = runParallel(admin, 2, "stepped", "slow");
    pauseScript(run, "stepped");
    assertEquals("running", status(run));
    assertEquals(409, save("slow", "slow.yaml", "{\"steps\":[{\"name\":\"changed\"}]}").statusCode());
    assertEquals(409, save("stepped", "stepped.yaml", STEPPED.replace("\"first\"", "\"renamed\"")).statusCode());
    try {
      ok(save("stepped", "stepped.yaml", STEPPED.replace("original", "corrected")), 200);
      ok(save("stepped", "login.json", LOGIN.replace("old-user", "new-user")), 200);
      ok(call("POST", "/execution/resume/" + run, admin, Map.of("scriptId", script("stepped"))), 200);
      waitForRuns();
      String output = output(run);
      assertEquals("passed", status(run), output);
      assertTrue(output.contains("Step first: old-user"), output);
      assertTrue(output.contains("Step second: new-user corrected"), output);
      assertTrue(output.contains("Step third: new-user end"), output);
      assertEquals(output.indexOf("Step first"), output.lastIndexOf("Step first"));
      assertTrue(output.contains("Updated in the running browser from JSON: data.login.user."), output);
    } finally { restoreScenarios(); }
  }

  @Test void jsonThatTheBrowserCannotTakeKeepsTheScriptPaused() throws Exception {
    int run = run(admin, "private");
    pauseScript(run, "private");
    try {
      ok(save("private", "login.json", LOGIN.replace("old-user", "new-user")), 200);
      var refused = call("POST", "/execution/resume/" + run, admin, Map.of("scriptId", script("private")));
      assertEquals(409, refused.statusCode());
      assertEquals("data", BackendSupport.JSON.readTree(refused.body()).path("reason").asText());
      assertEquals("paused", status(run));
      ok(call("POST", "/execution/resume/" + run, admin, Map.of("scriptId", script("private"), "keepLoadedData", true)), 200);
      waitForRuns();
      assertEquals("passed", status(run));
      assertTrue(output(run).contains("Step third: old-user end"));
    } finally { restoreScenarios(); }
  }

  // ---- Reports and result emails

  @Test void reportsAreReadFromTheDatabase() throws Exception {
    int run = run(admin, "quick");
    waitForRuns();
    var reports = ok(call("GET", "/execution/runs/" + run + "/artifacts", admin, null), 200);
    assertEquals(2, reports.size());
    for (var report : reports) {
      assertTrue(report.path("storedInDatabase").asBoolean());
      Files.delete(Path.of(String.valueOf(app.db.one("SELECT stored_path FROM execution_artifacts WHERE id=?", report.path("id").asInt()).get("storedPath"))));
      assertTrue(call("GET", "/execution/artifacts/" + report.path("id").asInt() + "/download", admin, null).body().contains("quick.yaml"));
    }
  }

  @Test void reportsFromBeforeAreCopiedIntoTheDatabase() throws Exception {
    int run = run(admin, "quick");
    waitForRuns();
    app.db.update("DELETE FROM execution_artifact_contents WHERE artifact_id IN (SELECT id FROM execution_artifacts WHERE run_id=?)", run);
    app.storeExistingReports();
    for (var report : ok(call("GET", "/execution/runs/" + run + "/artifacts", admin, null), 200)) assertTrue(report.path("storedInDatabase").asBoolean());
  }

  @Test void theResultIsMailedToTheChosenPeopleOnly() throws Exception {
    System.setProperty("MAIL_ENABLED", "true");
    try {
      var choice = Map.of("when", "failed", "recipients", List.of("lead@example.test", "client@example.test"), "attachReports", true);
      int passed = ok(call("POST", "/execution/run", admin, Map.of("scriptIds", List.of(script("quick")), "resultMail", choice)), 201).path("runId").asInt();
      waitUntil(() -> output(passed).contains("No result email"));
      assertTrue(mailServer.received.isEmpty());

      int failed = ok(call("POST", "/execution/run", admin, Map.of("scriptIds", List.of(script("failing")), "resultMail", choice)), 201).path("runId").asInt();
      waitUntil(() -> output(failed).contains("notification sent to 2 recipient(s)"));
      var mail = mailServer.received.remove();
      assertEquals(List.of("<lead@example.test>", "<client@example.test>"), mail.recipients());
      assertTrue(mail.content().contains("failing"));
      assertTrue(mail.content().contains("report.pdf"));
    } finally { System.setProperty("MAIL_ENABLED", "false"); }
  }

  @Test void aWrongMailChoiceIsRefused() throws Exception {
    for (var choice : List.of(Map.of("when", "always", "recipients", List.of("not-an-address")), Map.of("when", "always"), Map.of("when", "sometimes")))
      assertEquals(400, call("POST", "/execution/run", admin, Map.of("scriptIds", List.of(script("quick")), "resultMail", choice)).statusCode());
  }

  @Test void aScheduleKeepsItsMailAndParallelChoices() throws Exception {
    int id = ok(call("POST", "/execution/schedule", admin, Map.of("name", "Nightly", "scriptIds", List.of(script("quick"), script("dependent")),
        "cronExpression", "0 6 1 * *", "parallel", 2, "resultMail", Map.of("when", "always", "recipients", List.of("lead@example.test")))), 201).path("id").asInt();
    scan(id);
    waitForRuns();
    var run = app.db.one("SELECT result_mail->'recipients'->>0 AS recipient, run_metadata->>'parallel' AS parallel FROM execution_runs WHERE run_metadata->>'scheduleId'=?", String.valueOf(id));
    assertEquals(Map.of("recipient", "lead@example.test", "parallel", "2"), run);
  }

  // ---- Schedules

  @Test void onlyTheOwnerOrAnAdministratorChangesASchedule() throws Exception {
    var owner = user("tester", null);
    var other = user("tester", null);
    assign(owner, "quick");
    int id = schedule(owner.token, "0 6 1 * *", "");
    assertEquals(403, call("DELETE", "/execution/schedules/" + id, other.token, null).statusCode());
    assertEquals(403, call("PUT", "/execution/schedules/" + id, other.token, Map.of("isActive", false)).statusCode());
    assertFalse(listed(other.token, id).path("canManage").asBoolean());
    assertTrue(listed(owner.token, id).path("canManage").asBoolean());
    ok(call("DELETE", "/execution/schedules/" + id, admin, null), 200);
  }

  @Test void resumingAScheduleDoesNotRunAMissedOccurrence() throws Exception {
    int id = schedule(admin, "0 6 1 * *", "");
    ok(call("PUT", "/execution/schedules/" + id, admin, Map.of("isActive", false)), 200);
    app.db.update("UPDATE scheduled_runs SET next_run_at=NOW()-INTERVAL '3 days' WHERE id=?", id);
    ok(call("PUT", "/execution/schedules/" + id, admin, Map.of("isActive", true)), 200);
    assertEquals(1, count("SELECT count(*)::int AS n FROM scheduled_runs WHERE next_run_at>NOW() AND id=" + id));
  }

  @Test void anUnreachableTenantSkipsOneOccurrenceAndKeepsTheSchedule() throws Exception {
    var owner = user("tester", null);
    assign(owner, "quick");
    int id = schedule(owner.token, "0 6 1 * *", "offline");
    scan(id);
    var schedule = listed(owner.token, id);
    assertTrue(schedule.path("isActive").asBoolean());
    assertTrue(schedule.path("lastRunAt").isNull());
    assertEquals(1, count("SELECT count(*)::int AS n FROM scheduled_runs WHERE next_run_at>NOW() AND id=" + id));
    assertEquals(List.of("Scheduled run skipped"), titles(owner.token));
  }

  @Test void aDueScheduleJoinsTheQueueOnce() throws Exception {
    run(admin, "slow");
    int id = schedule(admin, "0 6 1 * *", "");
    scan(id);
    scan(id);
    assertEquals(1, count("SELECT count(*)::int AS n FROM execution_runs WHERE run_metadata->>'scheduleId'='" + id + "'"));
    waitForRuns();
    assertEquals(1, count("SELECT count(*)::int AS n FROM execution_runs WHERE status='passed' AND run_metadata->>'scheduleId'='" + id + "'"));
  }

  @Test void aRestartEndsWaitingRunsAndTellsTheirOwner() throws Exception {
    var tester = user("tester", null);
    app.db.update("INSERT INTO execution_runs(run_name,status,run_metadata,triggered_by) VALUES('Lost','queued','{\"engine\":\"playwright\"}'::jsonb,?)", tester.id);
    app.recoverInterruptedPlaywrightRuns();
    assertEquals(List.of("Execution interrupted"), titles(tester.token));
  }

  // ---- Helpers

  /** Lays out the few files Manager needs from a built Playwright project. */
  private static Path checkout() throws Exception {
    Path root = temporary.resolve("checkout");
    write(root, "package.json", "{\"type\":\"module\"}");
    write(root, "dist/src/runtime/yaml-test-runner.js", fixture("runner.js"));
    write(root, "dist/src/runtime/data-loader.js", fixture("loader.js"));
    write(root, "node_modules/js-yaml/package.json", "{\"name\":\"js-yaml\",\"main\":\"index.cjs\"}");
    write(root, "node_modules/js-yaml/index.cjs", fixture("yaml.cjs"));
    write(root, "yaml-tests/scenarios/quick.yaml", "{\"steps\":[{\"name\":\"one\",\"waitMs\":100}]}");
    write(root, "yaml-tests/scenarios/slow.yaml", "{\"steps\":[{\"name\":\"one\",\"waitMs\":2500}]}");
    write(root, "yaml-tests/scenarios/failing.yaml", "{\"steps\":[{\"name\":\"one\",\"fail\":true}]}");
    write(root, "yaml-tests/scenarios/dependent.yaml", "{\"steps\":[{\"name\":\"one\"}]}");
    write(root, "yaml-tests/scenarios/stepped.yaml", STEPPED);
    write(root, "yaml-tests/scenarios/private.yaml", STEPPED.replaceFirst("\\{", "{\"keepsDataPrivate\":true,"));
    write(root, "yaml-tests/scenarios/login.json", LOGIN);
    write(root, "yaml-tests/targets/offline.json", "{\"status\":\"ready\",\"app\":{\"baseUrl\":\"http://127.0.0.1:1\"}}");
    return root;
  }

  private static void write(Path root, String file, String content) throws Exception {
    Path path = root.resolve(file);
    Files.createDirectories(path.getParent());
    Files.writeString(path, content);
  }

  private static String fixture(String name) throws Exception {
    try (var source = ApiIntegrationTest.class.getResourceAsStream("/playwright-fixture/" + name)) {
      return new String(source.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
  }

  private record Person(int id, String name, String token, JsonNode login) {}

  private static JsonNode login(String name) throws Exception {
    return ok(call("POST", "/auth/login", null, Map.of("username", name, "password", "Password1", "platform", "test-automation")), 200);
  }

  private static Person user(String accountRole, String applicationRole) throws Exception {
    String name = "user" + ++users;
    int id = ok(call("POST", "/users", admin, Map.of("username", name, "email", name + "@example.test", "password", "Password1", "fullName", name,
        "role", accountRole, "platformAccess", List.of("test-automation"),
        "applicationRoles", applicationRole == null ? Map.of() : Map.of("test-automation", applicationRole))), 201).path("userId").asInt();
    var login = login(name);
    return new Person(id, name, login.path("token").asText(), login);
  }

  private static void assign(Person person, String... scenarios) throws Exception {
    var ids = new java.util.ArrayList<Integer>();
    for (String scenario : scenarios) ids.add(script(scenario));
    ok(call("PUT", "/scripts/assignments/" + person.id, admin, Map.of("scriptIds", ids)), 200);
  }

  private static Map<String, Object> notification(Integer user) {
    var body = new java.util.HashMap<String, Object>(Map.of("severity", "info", "summary", "Note", "detail", "Text", "icon", "pi pi-bell"));
    if (user != null) body.put("user_id", user);
    return body;
  }

  private static int script(String name) throws Exception {
    return ((Number) app.db.one("SELECT id FROM scripts WHERE name=?", name).get("id")).intValue();
  }

  private static int run(String token, String... scenarios) throws Exception { return runParallel(token, 1, scenarios); }

  private static int runParallel(String token, int parallel, String... scenarios) throws Exception {
    var ids = new java.util.ArrayList<Integer>();
    for (String scenario : scenarios) ids.add(script(scenario));
    return ok(call("POST", "/execution/run", token, Map.of("scriptIds", ids, "parallel", parallel)), 201).path("runId").asInt();
  }

  private static JsonNode details(int run) throws Exception { return ok(call("GET", "/execution/runs/" + run, admin, null), 200); }
  private static JsonNode lanes(int run) throws Exception { return details(run).path("runMetadata").path("lanes"); }

  private static JsonNode result(int run, String scenario) throws Exception {
    for (var result : details(run).path("results")) if (scenario.equals(result.path("scriptName").asText())) return result;
    throw new AssertionError(scenario + " is not part of run " + run);
  }

  private static String output(int run) throws Exception {
    return String.join("\n", ok(call("GET", "/execution/logs/" + run, admin, null), 200).findValuesAsText("message"));
  }

  private static void waitUntil(java.util.concurrent.Callable<Boolean> condition) throws Exception {
    for (int i = 0; i < 200; i++) {
      if (condition.call()) return;
      Thread.sleep(50);
    }
    throw new AssertionError("Condition was not met in time");
  }

  /** Pauses the scenario at its second step. */
  private static void pauseScript(int run, String scenario) throws Exception {
    waitUntil(() -> {
      for (var lane : lanes(run)) if (scenario.equals(lane.path("name").asText()) && lane.path("checkpoint").path("step").asInt() == 1) return true;
      return false;
    });
    ok(call("POST", "/execution/pause/" + run, admin, Map.of("scriptId", script(scenario))), 200);
    waitUntil(() -> "paused".equals(result(run, scenario).path("status").asText()));
  }

  private static HttpResponse<String> save(String scenario, String file, String content) throws Exception {
    Path path = temporary.resolve("checkout/yaml-tests/scenarios").toRealPath().resolve(file);
    return call("PUT", "/scripts/" + script(scenario) + "/configuration/file", admin, Map.of("path", path.toString(), "content", content));
  }

  private static void restoreScenarios() throws Exception {
    waitForRuns();
    write(temporary.resolve("checkout"), "yaml-tests/scenarios/stepped.yaml", STEPPED);
    write(temporary.resolve("checkout"), "yaml-tests/scenarios/login.json", LOGIN);
  }

  private static int schedule(String token, String cron, String target) throws Exception {
    return ok(call("POST", "/execution/schedule", token,
        Map.of("name", "Monthly", "scriptIds", List.of(script("quick")), "cronExpression", cron, "target", target)), 201).path("id").asInt();
  }

  /** Runs one schedule now, the way the background scan does. */
  private static void scan(int id) throws Exception {
    app.db.update("UPDATE scheduled_runs SET next_run_at=NOW()-INTERVAL '1 minute' WHERE id=?", id);
    app.runDueSchedules();
  }

  private static JsonNode listed(String token, int id) throws Exception {
    for (var schedule : ok(call("GET", "/execution/schedules", token, null), 200)) if (schedule.path("id").asInt() == id) return schedule;
    throw new AssertionError("Schedule " + id + " is not listed");
  }

  private static List<String> titles(String token) throws Exception {
    return ok(call("GET", "/notifications", token, null), 200).findValuesAsText("summary");
  }

  private static String status(int run) throws Exception { return String.valueOf(app.db.one("SELECT status::text AS status FROM execution_runs WHERE id=?", run).get("status")); }
  private static int count(String sql) throws Exception { return ((Number) app.db.one(sql).get("n")).intValue(); }

  private static HttpResponse<String> call(String method, String path, String token, Object body) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(base + path)).header("Content-Type", "application/json")
        .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(BackendSupport.JSON.writeValueAsString(body)));
    if (token != null) request.header("Authorization", "Bearer " + token);
    return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static JsonNode ok(HttpResponse<String> response, int status) throws Exception {
    assertEquals(status, response.statusCode(), response.body());
    return BackendSupport.JSON.readTree(response.body());
  }
}
