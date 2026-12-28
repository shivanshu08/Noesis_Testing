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

  @TempDir static Path temporary;

  @BeforeAll static void start() throws Exception {
    int port;
    try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
    Path checkout = checkout();
    Map.of("DB_NAME", System.getenv("NOESIS_TEST_DB"), "PORT", String.valueOf(port), "NOESIS_MASTER_PASSWORD", "Password1",
        "SCHEMA_PATH", "../database/schema.sql", "PLAYWRIGHT_AUTOMATION_PATH", checkout.toString(),
        "PLAYWRIGHT_REPORTS_PATH", temporary.resolve("reports").toString(), "MAIL_ENABLED", "false", "EXECUTION_QUEUE_LIMIT", "2").forEach(System::setProperty);
    app = new NoesisTestingApplication();
    app.db.execute("DROP SCHEMA public CASCADE; CREATE SCHEMA public");
    app.start();
    app.synchronizePlaywrightCatalog();
    base = "http://127.0.0.1:" + port + "/api";
    admin = login("shivanshu_dev").path("token").asText();
  }

  @AfterAll static void stop() { if (app != null) app.stop(); }

  @AfterEach void waitForRuns() throws Exception {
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
    write(root, "yaml-tests/scenarios/quick.yaml", "{\"steps\":[{\"name\":\"one\"}],\"waitMs\":100}");
    write(root, "yaml-tests/scenarios/slow.yaml", "{\"steps\":[{\"name\":\"one\"}],\"waitMs\":2500}");
    write(root, "yaml-tests/scenarios/failing.yaml", "{\"steps\":[{\"name\":\"one\"}],\"fail\":true}");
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

  private static int run(String token, String scenario) throws Exception {
    return ok(call("POST", "/execution/run", token, Map.of("scriptIds", List.of(script(scenario)))), 201).path("runId").asInt();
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
