package com.noesis;


import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import jakarta.mail.MessagingException;

class ExecutionFeature extends SuiteManagementFeature {
  private final ScheduledExecutorService scheduleExecutor = Executors.newSingleThreadScheduledExecutor();
  private record TraceTicket(int artifactId, Auth auth, Instant expires) {}
  private final Map<String,TraceTicket> traceTickets = new java.util.concurrent.ConcurrentHashMap<>();

  protected void run(HttpExchange ex, Auth auth) throws IOException, SQLException {
    edit(auth);
    Map<String, Object> b = body(ex);
    List<Integer> ids = intList(b.get("scriptIds"));
    int suiteId = intValue(b.get("suiteId"), 0);
    if (suiteId > 0) {
      requireSuiteAccess(auth, suiteId, "This suite contains scenarios not assigned to you.");
      if (!ids.equals(suiteScriptIds(suiteId)))
        throw new ApiException(409, "The saved suite has changed. Open it again from Test Suites to use its latest order.");
    }
    if (ids.isEmpty()) throw new ApiException(400, "At least one script ID is required.");
    if ("tester".equals(auth.role) && !hasAssignedScripts(auth.userId, ids)) {
      throw new ApiException(403, "Access denied: One or more scripts are not assigned to you.");
    }
    String profile = dependencyProfile(suiteId);
    ScriptExecutionPlan plan = checkedPlan(auth, ids, profile);
    if (plan.orderedScriptIds.isEmpty()) throw new ApiException(400, "At least one valid script ID is required.");
    List<Map<String, Object>> scripts = scriptsForExecution(plan.orderedScriptIds);
    if (scripts.isEmpty()) throw new ApiException(400, "No valid active scripts found.");
    String runName = str(b.get("suiteName")).isBlank() ? "Run " + Instant.now().toString().replace('T', ' ').substring(0, 19) : str(b.get("suiteName"));
    int runId=startPlaywrightRun(runName,scripts,b,auth.userId,plan,profile,null);
    int queuePosition = queuedRunIds.indexOf(runId) + 1;
    send(ex, 201, Map.of("runId", runId, "queuePosition", queuePosition, "message", queuePosition > 0 ? "Execution queued." : "Execution started.", "totalScripts", scripts.size(), "resolvedScriptIds", plan.orderedScriptIds, "autoIncludedDependencyIds", plan.autoIncludedDependencyIds));
  }

  private String dependencyProfile(int suiteId) throws SQLException {
    if (suiteId <= 0) return "configured";
    var suite = db.one("SELECT coalesce(tags @> '[\"intake\"]'::jsonb, false) AS intake FROM test_suites WHERE id=?", suiteId);
    return suite != null && Boolean.TRUE.equals(suite.get("intake")) ? "intake" : "base";
  }

  private Map<Integer,List<Integer>> catalogDependencies(String profile) throws IOException,SQLException {
    if ("configured".equals(profile)) return Map.of();
    Path base = automationWorkspace().resolve("yaml-tests");
    Path planFile = base.resolve("run-plan.json");
    if (!Files.isRegularFile(planFile)) return Map.of();
    var definitions = JSON.readTree(planFile.toFile()).path("scripts");
    var idsByPath = new LinkedHashMap<String,Integer>();
    for (var row : db.rows("SELECT id, file_path FROM scripts")) {
      idsByPath.put(str(row.get("filePath")).replace('\\', '/'), intValue(row.get("id"), 0));
    }
    var scriptIds = new LinkedHashMap<String,Integer>();
    definitions.fields().forEachRemaining(entry -> {
      Integer id = idsByPath.get(entry.getValue().path("file").asText().replace('\\', '/'));
      if (id != null) scriptIds.put(entry.getKey(), id);
    });
    Path intakeFile = base.resolve("run-plan-intake.json");
    var overrides = "intake".equals(profile) && Files.isRegularFile(intakeFile)
        ? JSON.readTree(intakeFile.toFile()).path("scripts") : JSON.createObjectNode();
    var dependencies = new LinkedHashMap<Integer,List<Integer>>();
    for (var entry : scriptIds.entrySet()) {
      var after = overrides.path(entry.getKey()).path("after");
      if (after.isMissingNode()) after = definitions.path(entry.getKey()).path("after");
      List<Integer> ids = new ArrayList<>();
      for (var dependency : after) {
        // An unregistered prerequisite is an error if this scenario is selected.
        ids.add(scriptIds.getOrDefault(dependency.asText(), -1));
      }
      dependencies.put(entry.getValue(), ids);
    }
    return dependencies;
  }

  private ScriptExecutionPlan checkedPlan(Auth auth, List<Integer> ids, String profile) throws IOException, SQLException {
    var plan = resolveScriptExecutionPlan(ids, catalogDependencies(profile));
    if (!plan.missingScriptIds.isEmpty()) {
      String unavailable = plan.missingScriptIds.contains(-1) ? "Refresh the catalog to register missing prerequisites."
          : "Missing or inactive scenarios or prerequisites: " + plan.missingScriptIds;
      throw new ApiException(400, unavailable);
    }
    if ("tester".equals(auth.role) && !hasAssignedScripts(auth.userId, plan.orderedScriptIds))
      throw new ApiException(403, "A scenario or prerequisite is not assigned to you.");
    return plan;
  }

  protected void validateScenario(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    edit(auth);
    requireScriptAccess(auth, id);
    var request = body(ex);
    var plan = checkedPlan(auth, List.of(id), "configured");
    var scripts = scriptsForExecution(plan.orderedScriptIds);
    Path root = automationWorkspace().toRealPath();
    Map<String,String> draft = Map.of();
    if (request.containsKey("content")) {
      Path path = authorizedFile(auth, id, str(request.get("path")), false);
      draft = Map.of("path", path.toString(), "content", str(request.get("content")));
    }
    var issues = PlaywrightPreflight.check(root, scripts, checkedTarget(root, request.get("target")), draft);
    send(ex, 200, Map.of("valid", issues.isEmpty(), "issues", issues));
  }

  protected void checkEnvironment(HttpExchange ex, Auth auth) throws IOException {
    edit(auth);
    Path root = automationWorkspace().toRealPath();
    send(ex,200,checkTargetEnvironment(root,body(ex).get("target")));
  }

  private record RetryPlan(ScriptExecutionPlan plan, List<Map<String,Object>> scripts, Map<String,Object> options,
      String profile, String name, List<Map<String,Object>> rows, String revision) {}

  private RetryPlan retryPlan(Auth auth, int sourceId) throws IOException, SQLException {
    edit(auth);
    var source = db.one("SELECT run_name, status, run_metadata, environment, result_mail FROM execution_runs WHERE id=?", sourceId);
    if (source == null) throw new ApiException(404, "Original run not found.");
    if (!Set.of("failed", "error", "stopped").contains(str(source.get("status"))))
      throw new ApiException(409, "Retry is available after a run ends with failed scenarios.");
    var results = db.rows("""
        SELECT script_id, status, blocked_by_script_id, yaml_hash FROM execution_results
        WHERE run_id=? ORDER BY id
        """, sourceId);
    if ("tester".equals(auth.role) && !hasAssignedScripts(auth.userId,
        results.stream().map(row -> intValue(row.get("scriptId"), 0)).toList()))
      throw new ApiException(403, "This run contains scenarios you cannot retry.");
    Map<Integer,Map<String,Object>> original = new LinkedHashMap<>();
    List<Integer> retryIds = new ArrayList<>();
    for (var result : results) {
      int id = intValue(result.get("scriptId"), 0);
      original.put(id, result);
      if (Set.of("failed", "error").contains(str(result.get("status"))) || result.get("blockedByScriptId") != null) retryIds.add(id);
    }
    if (retryIds.isEmpty()) throw new ApiException(409, "This run has no failed or blocked scenarios to retry.");
    var metadata = JSON.valueToTree(source.get("runMetadata"));
    String profile = metadata.path("planProfile").asText("configured");
    var plan = checkedPlan(auth, retryIds, profile);
    var scripts = scriptsForExecution(plan.orderedScriptIds);
    var options = new LinkedHashMap<>(Map.<String,Object>of(
        "mode", metadata.path("mode").asText("postExecution"), "target", metadata.path("target").asText(""),
        "headless", metadata.path("headless").asBoolean(true), "continueOnFailure", metadata.path("continueOnFailure").asBoolean(false),
        "environment", str(source.get("environment")), "parallel", metadata.path("parallel").asInt(1)));
    if (source.get("resultMail") != null) options.put("resultMail", source.get("resultMail"));
    Path root = automationWorkspace().toRealPath();
    List<Map<String,Object>> rows = new ArrayList<>();
    List<String> revisions = new ArrayList<>();
    for (var script : scripts) {
      int id = intValue(script.get("id"), 0);
      var previous = original.getOrDefault(id, Map.of());
      String oldHash = str(previous.get("yamlHash"));
      String currentHash = PlaywrightRun.fingerprint(Files.readString(PlaywrightRun.file(root, script)));
      String reason = plan.autoIncludedDependencyIds.contains(id) ? "prerequisite"
          : previous.get("blockedByScriptId") != null ? "blocked" : "failed";
      Map<String,Object> row = new LinkedHashMap<>();
      row.put("scriptId", id);
      row.put("name", script.get("name"));
      row.put("reason", reason);
      row.put("blockedByScriptId", previous.get("blockedByScriptId"));
      row.put("yamlRevision", oldHash.isBlank() ? "unknown" : oldHash.equals(currentHash) ? "same" : "changed");
      rows.add(row);
      revisions.add(id + ":" + currentHash + ":" + plan.dependencies.get(id));
    }
    return new RetryPlan(plan, scripts, options, profile, "Retry failed: " + str(source.get("runName")), rows,
        PlaywrightRun.fingerprint(String.join("\n", revisions)));
  }

  protected void previewRetry(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    var retry = retryPlan(auth, id);
    send(ex, 200, Map.of("scripts", retry.rows, "revision", retry.revision, "options", retry.options));
  }

  protected void retryFailed(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    String revision = str(body(ex).get("revision"));
    synchronized (playwrightControls) {
      var retry = retryPlan(auth, id);
      if (!retry.revision.equals(revision)) throw new ApiException(409, "The YAML or dependency plan changed. Open Retry Failed again to review it.");
      int newId = startPlaywrightRun(trim(retry.name, 200), retry.scripts, retry.options, auth.userId, retry.plan, retry.profile, id);
      send(ex, 201, Map.of("runId", newId));
    }
  }

  protected List<Map<String, Object>> scriptsForExecution(List<Integer> orderedIds) throws SQLException {
    List<Map<String, Object>> rows = db.rows("SELECT id, name, file_path FROM scripts WHERE is_active = TRUE AND id IN (" + placeholders(orderedIds.size()) + ")", orderedIds.toArray());
    Map<Integer, Map<String, Object>> byId = new LinkedHashMap<>();
    for (Map<String, Object> row : rows) byId.put(intValue(row.get("id"), 0), row);
    List<Map<String, Object>> ordered = new ArrayList<>();
    for (Integer id : orderedIds) {
      Map<String, Object> row = byId.get(id);
      if (row != null) ordered.add(row);
    }
    return ordered;
  }

  /** What the run and schedule dialogs may offer on this server. */
  protected void executionOptions(HttpExchange ex, Auth auth) throws IOException, SQLException {
    edit(auth);
    var people = db.rows("""
        SELECT u.full_name AS name, u.email FROM users u
        WHERE u.is_active AND u.email <> '' AND ('test-automation' = ANY(u.platform_access)
          OR EXISTS (SELECT 1 FROM platform_entitlements e WHERE e.user_id = u.id AND e.platform_id = 'test-automation'
            AND (e.expires_at IS NULL OR e.expires_at > NOW())))
        ORDER BY u.full_name
        """).stream().filter(person -> validEmail(str(person.get("email")))).toList();
    send(ex, 200, Map.of("maxParallel", maxParallel(), "mailEnabled", mailConfigured(), "people", people));
  }

  private void controlRun(HttpExchange ex, Auth auth, int id, String operation) throws IOException, SQLException {
    edit(auth);
    if("tester".equals(auth.role)) {
      List<Integer> scripts=db.rows("SELECT script_id FROM execution_results WHERE run_id=?",id).stream()
          .map(r->intValue(r.get("scriptId"),0)).toList();
      if(scripts.isEmpty()||!hasAssignedScripts(auth.userId,scripts)) throw new ApiException(403,"Run includes unassigned scenarios.");
    }
    var request=body(ex);
    int scriptId=intValue(request.get("scriptId"),0);
    synchronized(playwrightControls) {
      var run=playwrightControls.get(id);
      var waiting=playwrightQueue.get(id);
      if(waiting!=null) {
        if(!"stop".equals(operation)) throw new ApiException(409,"This run is still waiting in the queue.");
        waiting.cancelQueued();
        playwrightQueue.remove(id);
        queuedRunIds=List.copyOf(playwrightQueue.keySet());
        send(ex,200,message("Removed from the run queue."));
        return;
      }
      if(run==null) throw new ApiException(409,"This run has no active Playwright process.");
      String detail;
      try {
        detail=switch(operation) {
          case "stop" -> {run.stop(scriptId);yield scriptId>0?"Stopping this script.":"Stopping the active execution.";}
          case "pause" -> {run.pause(scriptId);yield "Pause requested at the next top-level step.";}
          case "resume" -> {run.resume(scriptId,Boolean.TRUE.equals(request.get("keepLoadedData")));yield "Execution resumed from the pending step.";}
          case "validate" -> {run.validateCurrent();yield "Pending YAML correction is valid.";}
          default -> throw new IllegalArgumentException("Unknown control operation");
        };
      } catch(IllegalStateException|IllegalArgumentException e){throw new ApiException(409,e.getMessage());}
      send(ex,200,message(detail));
    }
  }
  protected void stopRun(HttpExchange ex,Auth auth,int id) throws IOException,SQLException {controlRun(ex,auth,id,"stop");}
  protected void pauseRun(HttpExchange ex,Auth auth,int id) throws IOException,SQLException {controlRun(ex,auth,id,"pause");}
  protected void resumeRun(HttpExchange ex,Auth auth,int id) throws IOException,SQLException {controlRun(ex,auth,id,"resume");}
  protected void rebuildRun(HttpExchange ex,Auth auth,int id) throws IOException,SQLException {controlRun(ex,auth,id,"validate");}

  protected void runs(HttpExchange ex, Auth auth, Map<String, String> q) throws IOException, SQLException {
    reconcileAbandonedRunningRuns();
    List<Object> params = new ArrayList<>();
    String where = "WHERE 1=1";
    if (q.containsKey("status") && !q.get("status").isBlank()) { where += " AND er.status = ?::run_status"; params.add(q.get("status")); }
    if ("tester".equals(auth.role)) {
      where += " AND EXISTS (SELECT 1 FROM execution_results eres WHERE eres.run_id = er.id AND eres.script_id IN (SELECT sa.script_id FROM script_assignments sa WHERE sa.user_id = ?))";
      params.add(auth.userId);
    }
    params.add(Integer.parseInt(q.getOrDefault("limit", "50")));
    params.add(Integer.parseInt(q.getOrDefault("offset", "0")));
    List<Map<String, Object>> rows = db.rows("""
        SELECT er.id, er.run_name, er.run_type, er.suite_id, er.status, er.total_scripts,
          er.passed_count, er.failed_count, er.error_count, er.skipped_count,
          er.duration_ms, er.environment, er.run_metadata, er.triggered_by,
          er.started_at, er.completed_at, er.created_at,
          u.full_name AS triggered_by_name,
          COALESCE(ac.artifact_count, 0)::int AS artifact_count
        FROM execution_runs er
        LEFT JOIN users u ON er.triggered_by = u.id
        LEFT JOIN (
          SELECT run_id, COUNT(*)::int AS artifact_count
          FROM execution_artifacts
          WHERE artifact_type IN ('html', 'pdf')
          GROUP BY run_id
        ) ac ON ac.run_id = er.id
        """ + where + " ORDER BY er.created_at DESC LIMIT ? OFFSET ?", params.toArray());
    for (Map<String, Object> row : rows) {
      row.put("runMetadata", enrichRunListMetadata(row));
      putQueuePosition(row);
      shapeRunResponse(row);
    }
    send(ex, 200, rows);
  }

  @SuppressWarnings("unchecked")
  protected Map<String, Object> enrichRunListMetadata(Map<String, Object> run) {
    Map<String, Object> metadata = new LinkedHashMap<>();
    Object raw = run.get("runMetadata");
    if (raw instanceof Map<?, ?> map) {
      for (Map.Entry<?, ?> entry : map.entrySet()) metadata.put(str(entry.getKey()), entry.getValue());
    }
    if ("playwright".equals(metadata.get("engine"))) return metadata;
    putDefault(metadata, "executionSource", env.value("ST_AUTOMATION_SOURCE", "git"));
    putDefault(metadata, "gitRepoUrl", gitRepositoryUrl());
    putDefault(metadata, "gitRepoName", gitRepositoryName());
    putDefault(metadata, "gitBranch", env.value("ST_AUTOMATION_GIT_BRANCH", "main"));
    putDefault(metadata, "workspacePath", env.value("ST_AUTOMATION_GIT_CACHE_PATH", env.value("ST_AUTOMATION_PATH", "")));
    putDefault(metadata, "environment", str(run.get("environment")));
    putDefault(metadata, "startedAt", str(run.get("startedAt")));
    putDefault(metadata, "completedAt", str(run.get("completedAt")));
    putDefault(metadata, "finalStatus", str(run.get("status")));
    int artifactCount = intValue(run.get("artifactCount"), 0);
    if (artifactCount > 0) putDefault(metadata, "artifactCount", artifactCount);
    return metadata;
  }

  protected void runDetails(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    reconcileFinishedRunIfNeeded(id);
    Map<String, Object> run = db.one("SELECT er.*, u.full_name AS triggered_by_name FROM execution_runs er LEFT JOIN users u ON er.triggered_by = u.id WHERE er.id = ?", id);
    if (run == null) throw new ApiException(404, "Run not found.");
    requireRunAccess(auth, id);
    if ("viewer".equals(auth.role)) run.remove("resultMail");
    List<Map<String, Object>> results = db.rows("""
        SELECT eres.*, s.name AS script_name, s.class_name, prerequisite.name AS blocked_by_name
        FROM execution_results eres JOIN scripts s ON eres.script_id = s.id
        LEFT JOIN scripts prerequisite ON prerequisite.id=eres.blocked_by_script_id
        WHERE eres.run_id = ? ORDER BY eres.id
        """, id);
    if ("tester".equals(auth.role)) {
      Set<Integer> assigned = db.rows("SELECT script_id FROM script_assignments WHERE user_id=?", auth.userId).stream()
          .map(row -> intValue(row.get("scriptId"), 0)).collect(Collectors.toSet());
      results = results.stream().filter(row -> assigned.contains(intValue(row.get("scriptId"), 0))).toList();
      for (var result : results) {
        if (!assigned.contains(intValue(result.get("blockedByScriptId"), 0))) result.remove("blockedByName");
      }
    }
    addFlakyMetrics(results);
    run.put("results", results);
    run.put("failureGroups", failureGroups(results));
    run.put("runMetadata", enrichRunMetadata(run));
    putQueuePosition(run);
    shapeRunResponse(run);
    send(ex, 200, run);
  }

  /** Testers may open a run when at least one of its scenarios is assigned to them. */
  private void requireRunAccess(Auth auth, int runId) throws SQLException {
    if (!"tester".equals(auth.role)) return;
    int visible = intValue(db.one("""
        SELECT COUNT(*)::int AS count
        FROM execution_results eres
        WHERE eres.run_id = ? AND eres.script_id IN (SELECT script_id FROM script_assignments WHERE user_id = ?)
        """, runId, auth.userId).get("count"), 0);
    if (visible == 0) throw new ApiException(403, "Access denied: You are not assigned to any scripts in this execution run.");
  }

  protected List<Map<String, Object>> failureGroups(List<Map<String, Object>> results) {
    Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
    for (Map<String, Object> result : results) {
      String status = str(result.get("status")).toLowerCase(Locale.ROOT);
      if (!Set.of("failed", "error").contains(status)) continue;

      String raw = firstNonBlank(str(result.get("errorMessage")), extractFailureLine(str(result.get("logOutput"))), "Unclassified failure");
      String signature = failureSignature(raw);
      Map<String, Object> group = groups.computeIfAbsent(signature, key -> {
        Map<String, Object> created = new LinkedHashMap<>();
        created.put("signature", key);
        created.put("message", trim(raw, 260));
        created.put("count", 0);
        created.put("scriptIds", new ArrayList<Integer>());
        created.put("scriptNames", new ArrayList<String>());
        return created;
      });
      group.put("count", intValue(group.get("count"), 0) + 1);
      @SuppressWarnings("unchecked")
      List<Integer> scriptIds = (List<Integer>) group.get("scriptIds");
      @SuppressWarnings("unchecked")
      List<String> scriptNames = (List<String>) group.get("scriptNames");
      int scriptId = intValue(result.get("scriptId"), 0);
      if (scriptId > 0 && !scriptIds.contains(scriptId)) scriptIds.add(scriptId);
      String scriptName = firstNonBlank(str(result.get("scriptName")), "Script #" + scriptId);
      if (!scriptNames.contains(scriptName)) scriptNames.add(scriptName);
    }
    return groups.values().stream()
        .sorted((a, b) -> Integer.compare(intValue(b.get("count"), 0), intValue(a.get("count"), 0)))
        .toList();
  }

  protected static String extractFailureLine(String output) {
    if (output == null || output.isBlank()) return "";
    for (String line : output.split("\\R")) {
      String normalized = line.toLowerCase(Locale.ROOT);
      if (normalized.contains("exception") || normalized.contains("assertion") || normalized.contains("failed") || normalized.contains("error")) {
        return line.trim();
      }
    }
    return "";
  }

  protected String failureSignature(String value) {
    String normalized = str(value).toLowerCase(Locale.ROOT)
        .replaceAll("\\b\\d+\\b", "#")
        .replaceAll("0x[0-9a-f]+", "0x#")
        .replaceAll("[\"'`].{1,80}?[\"'`]", "\"...\"")
        .replaceAll("\\s+", " ")
        .trim();
    if (normalized.isBlank()) return "unclassified failure";
    return trim(normalized, 140);
  }

  private void putQueuePosition(Map<String, Object> run) {
    int position = queuedRunIds.indexOf(intValue(run.get("id"), 0)) + 1;
    if (position > 0) run.put("queuePosition", position);
  }

  protected void shapeRunResponse(Map<String, Object> run) {
    Object displayName = firstNonBlank(str(run.get("triggeredByName")), str(run.get("username")), "System");
    run.put("triggeredBy", displayName);
  }

  protected void stats(HttpExchange ex, Auth auth) throws IOException, SQLException {
    reconcileAbandonedRunningRuns();
    Object[] userParam = "tester".equals(auth.role) ? new Object[]{auth.userId} : new Object[]{};
    String runFilter = "tester".equals(auth.role)
        ? " WHERE EXISTS (SELECT 1 FROM execution_results eres WHERE eres.run_id = er.id AND eres.script_id IN (SELECT sa.script_id FROM script_assignments sa WHERE sa.user_id = ?))"
        : "";
    String andOrWhere = runFilter.isBlank() ? " WHERE " : " AND ";
    boolean tester = "tester".equals(auth.role);
    Object[] historyParams = tester ? new Object[]{auth.userId} : userParam;

    Number totalScripts = tester
        ? (Number) db.one("""
            SELECT COUNT(*)::int AS count
            FROM scripts s
            JOIN script_assignments sa ON sa.script_id = s.id
            WHERE s.is_active = TRUE AND sa.user_id = ?
            """, auth.userId).get("count")
        : (Number) db.one("SELECT COUNT(*)::int AS count FROM scripts WHERE is_active = TRUE").get("count");
    Number totalRuns = (Number) db.one("SELECT COUNT(*)::int AS count FROM execution_runs er" + runFilter, userParam).get("count");
    Number recentRuns = (Number) db.one("SELECT COUNT(*)::int AS count FROM execution_runs er" + runFilter + andOrWhere + "er.created_at >= NOW() - INTERVAL '7 days'", userParam).get("count");
    Number running = (Number) db.one("SELECT COUNT(*)::int AS count FROM execution_runs er" + runFilter + andOrWhere + "er.status IN ('queued'::run_status, 'running'::run_status, 'paused'::run_status)", userParam).get("count");
    Object passRate = db.one("SELECT COALESCE(ROUND(AVG(CASE WHEN er.status = 'passed' THEN 100 ELSE 0 END), 1), 0) AS rate FROM execution_runs er" + runFilter + andOrWhere + "er.status IN ('passed','failed') AND er.created_at >= NOW() - INTERVAL '30 days'", userParam).get("rate");
    List<Map<String, Object>> recentHistory = db.rows("""
        SELECT er.created_at::date AS date,
          CASE WHEN eres.status = 'passed'::result_status THEN 'passed' ELSE 'failed' END AS status,
          COUNT(*)::int AS count
        FROM execution_runs er
        JOIN execution_results eres ON eres.run_id = er.id
        WHERE er.created_at >= NOW() - INTERVAL '30 days'
          AND eres.status IN ('passed'::result_status, 'failed'::result_status, 'error'::result_status)
          """ + (tester ? "AND eres.script_id IN (SELECT script_id FROM script_assignments WHERE user_id = ?) " : "") + """
        GROUP BY er.created_at::date, CASE WHEN eres.status = 'passed'::result_status THEN 'passed' ELSE 'failed' END
        ORDER BY date
        """, historyParams);
    List<Map<String, Object>> categoryStats = db.rows("""
        SELECT sc.name, sc.color, COUNT(s.id)::int AS count
        FROM script_categories sc
        LEFT JOIN scripts s ON s.category_id = sc.id AND s.is_active = TRUE
          """ + (tester ? "AND s.id IN (SELECT script_id FROM script_assignments WHERE user_id = ?) " : "") + """
        GROUP BY sc.id ORDER BY sc.sort_order
        """, tester ? new Object[]{auth.userId} : userParam);
    List<Map<String,Object>> attention = db.rows("""
        WITH history AS (
          SELECT s.id AS script_id,s.name,er.id AS run_id,er.created_at,er.status AS run_status,
            eres.status,eres.duration_ms,
            row_number() OVER(PARTITION BY s.id ORDER BY er.created_at DESC,er.id DESC) AS position,
            lag(eres.status) OVER(PARTITION BY s.id ORDER BY er.created_at,er.id) AS previous_status,
            lag(eres.duration_ms) OVER(PARTITION BY s.id ORDER BY er.created_at,er.id) AS previous_duration
          FROM execution_results eres
          JOIN execution_runs er ON er.id=eres.run_id
          JOIN scripts s ON s.id=eres.script_id AND s.is_active
          WHERE er.run_metadata->>'engine'='playwright'
            AND eres.status IN ('passed'::result_status,'failed'::result_status,'error'::result_status)
            AND er.created_at >= now()-interval '90 days'
            AND (?::int IS NULL OR s.id IN (SELECT script_id FROM script_assignments WHERE user_id=?))
        )
        SELECT script_id AS "scriptId",name,
          count(*) FILTER(WHERE position<=10)::int AS "recentRuns",
          count(*) FILTER(WHERE position<=10 AND status='passed')::int AS "recentPassed",
          count(*) FILTER(WHERE position<=10 AND status IN ('failed','error'))::int AS "recentFailed",
          round(100.0*count(*) FILTER(WHERE position<=10 AND status IN ('failed','error'))/
            nullif(count(*) FILTER(WHERE position<=10),0),1) AS "failureRate",
          round(avg(duration_ms) FILTER(WHERE position<=10))::bigint AS "averageDurationMs",
          round(avg(duration_ms) FILTER(WHERE position BETWEEN 11 AND 20))::bigint AS "previousAverageDurationMs",
          count(*) FILTER(WHERE position<=10 AND previous_status IS NOT NULL AND status<>previous_status)::int AS "outcomeChanges"
        FROM history GROUP BY script_id,name
        HAVING count(*) FILTER(WHERE position<=10)>=3
        ORDER BY
          (count(*) FILTER(WHERE position<=10 AND previous_status IS NOT NULL AND status<>previous_status)) DESC,
          avg(duration_ms) FILTER(WHERE position<=10) DESC
        LIMIT 12
        """, tester?auth.userId:null,tester?auth.userId:null);
    send(ex, 200, Map.of("totalScripts", totalScripts, "totalRuns", totalRuns, "recentRuns", recentRuns, "passRate", passRate, "runningCount", running, "recentHistory", recentHistory, "categoryStats", categoryStats,"scenarioAttention",attention));
  }

  protected void executionLogs(HttpExchange ex, Auth auth, int runId, Map<String, String> q) throws IOException, SQLException {
    requireRunAccess(auth, runId);
    send(ex, 200, db.rows("""
        SELECT l.id, l.run_id, r.script_id, l.log_level AS level, l.message, l.timestamp
        FROM execution_logs l LEFT JOIN execution_results r ON r.id = l.result_id
        WHERE l.run_id = ? AND l.id > ? ORDER BY l.timestamp ASC, l.id ASC
        """, runId, intValue(q.get("after"), 0)));
  }

  protected void artifacts(HttpExchange ex, Auth auth, int runId) throws IOException, SQLException {
    requireRunAccess(auth, runId);
    if(db.one("SELECT id FROM execution_runs WHERE id=? AND run_metadata->>'engine'='playwright'",runId)!=null) {
      String sql = """
          SELECT id, run_id, script_id, artifact_type, file_name, file_size_bytes, mime_type, created_at,
            EXISTS(SELECT 1 FROM execution_artifact_contents c WHERE c.artifact_id = execution_artifacts.id) AS stored_in_database
          FROM execution_artifacts WHERE run_id=?""";
      var rows = "tester".equals(auth.role)
          ? db.rows(sql + " AND script_id IN (SELECT script_id FROM script_assignments WHERE user_id=?) ORDER BY script_id,id", runId, auth.userId)
          : db.rows(sql + " ORDER BY script_id,id", runId);
      send(ex,200,rows);
      return;
    }
    reconcileFinishedRunIfNeeded(runId);
    List<Map<String, Object>> rows = artifactRows(runId);
    List<Map<String, Object>> visible = visibleArtifacts(runId, rows);
    if (visible.isEmpty()) {
      ensureOutputArtifactsForRun(runId);
      visible = visibleArtifacts(runId, artifactRows(runId));
    }
    send(ex, 200, visible);
  }

  protected void reconcileFinishedRunIfNeeded(int runId) {
    try {
      Map<String, Object> run = db.one("SELECT run_name, status, total_scripts FROM execution_runs WHERE id = ? AND COALESCE(run_metadata->>'engine','') <> 'playwright'", runId);
      if (run == null || !"running".equalsIgnoreCase(str(run.get("status"))) || activeProcesses.containsKey(runId)) return;

      List<Map<String, Object>> logRows = db.rows("SELECT message FROM execution_logs WHERE run_id = ? ORDER BY timestamp ASC, id ASC", runId);
      String output = logRows.stream().map(row -> str(row.get("message"))).collect(Collectors.joining(System.lineSeparator()));
      String lower = output.toLowerCase(Locale.ROOT);
      boolean buildSuccess = lower.contains("build success");
      boolean buildFailure = lower.contains("build failure");
      if (!buildSuccess && !buildFailure) return;

      ResultSummary summary = parseTestResults(output);
      int totalScripts = Math.max(1, intValue(run.get("totalScripts"), 1));
      if (summary.total() == 0) {
        summary = buildSuccess ? new ResultSummary(totalScripts, 0, 0, 0) : new ResultSummary(0, totalScripts, 0, 0);
      }
      String status = buildSuccess && summary.failed == 0 && summary.errors == 0 ? "passed" : "failed";

      db.update("UPDATE execution_runs SET status = ?::run_status, passed_count = ?, failed_count = ?, error_count = ?, skipped_count = ?, completed_at = COALESCE(completed_at, NOW()), duration_ms = COALESCE(duration_ms, EXTRACT(EPOCH FROM (NOW() - started_at))::int * 1000), run_metadata = COALESCE(run_metadata, '{}'::jsonb) || ?::jsonb WHERE id = ? AND status = 'running'::run_status",
          status, summary.passed, summary.failed, summary.errors, summary.skipped,
          json(Map.of("finalStatus", status, "reconciledFromLogs", true, "completedAt", Instant.now().toString(),
              "resultSummary", Map.of("passed", summary.passed, "failed", summary.failed, "errors", summary.errors, "skipped", summary.skipped))), runId);
      db.update("UPDATE execution_results SET status = ?::result_status, completed_at = COALESCE(completed_at, NOW()), log_output = COALESCE(log_output, ?) WHERE run_id = ? AND status IN ('queued','running')", status, output, runId);
      ensureOutputArtifactsForRun(runId);
      sendExecutionCompletionMail(runId, str(run.getOrDefault("runName", "Run #" + runId)), status, summary, null);
    } catch (Exception ignored) {}
  }

  protected void reconcileAbandonedRunningRuns() {
    try {
      int staleMinutes = Math.max(5, env.intValue("EXECUTION_STALE_GRACE_MINUTES", 120));
      List<Map<String, Object>> rows = db.rows("""
          SELECT id, run_name, total_scripts
          FROM execution_runs
          WHERE status = 'running'::run_status AND COALESCE(run_metadata->>'engine','') <> 'playwright'
            AND (started_at IS NULL OR started_at <= NOW() - (? || ' minutes')::interval)
          ORDER BY started_at ASC NULLS FIRST
          LIMIT 100
          """, staleMinutes);

      for (Map<String, Object> row : rows) {
        int runId = intValue(row.get("id"), 0);
        if (runId <= 0 || activeProcesses.containsKey(runId)) continue;

        reconcileFinishedRunIfNeeded(runId);
        Map<String, Object> current = db.one("SELECT status FROM execution_runs WHERE id = ?", runId);
        if (current == null || !"running".equalsIgnoreCase(str(current.get("status")))) continue;

        int totalScripts = Math.max(1, intValue(row.get("totalScripts"), 1));
        String message = "Execution was marked as error because the backend no longer has an active process for this stale running run.";
        db.update("""
            UPDATE execution_runs
            SET status = 'error'::run_status,
                error_count = GREATEST(COALESCE(error_count, 0), ?),
                completed_at = COALESCE(completed_at, NOW()),
                duration_ms = COALESCE(duration_ms, EXTRACT(EPOCH FROM (NOW() - started_at))::int * 1000),
                run_metadata = COALESCE(run_metadata, '{}'::jsonb) || ?::jsonb
            WHERE id = ? AND status = 'running'::run_status
            """, totalScripts, json(Map.of(
                "finalStatus", "error",
                "abandonedRunningRun", true,
                "reconciledAt", Instant.now().toString(),
                "staleGraceMinutes", staleMinutes)), runId);
        db.update("""
            UPDATE execution_results
            SET status = 'error'::result_status,
                completed_at = COALESCE(completed_at, NOW()),
                error_message = COALESCE(error_message, ?)
            WHERE run_id = ? AND status IN ('queued','running')
            """, message, runId);
        logExecution(runId, "WARN", message);
      }
    } catch (Exception ignored) {}
  }

  protected List<Map<String, Object>> artifactRows(int runId) throws SQLException {
    return db.rows("""
        SELECT * FROM execution_artifacts
        WHERE run_id = ? AND artifact_type IN ('html', 'pdf')
        ORDER BY
          CASE
            WHEN file_name ILIKE 'execution-output.%%' THEN 3
            WHEN artifact_type = 'html' THEN 0
            WHEN artifact_type = 'pdf' THEN 1
            ELSE 3
          END,
          created_at ASC
        """, runId);
  }

  protected List<Map<String, Object>> visibleArtifacts(int runId, List<Map<String, Object>> rows) throws SQLException {
    List<String> scriptNames = db.rows("""
        SELECT LOWER(s.name) AS name
        FROM execution_results er
        JOIN scripts s ON s.id = er.script_id
        WHERE er.run_id = ?
        """, runId).stream().map(row -> str(row.get("name"))).filter(s -> !s.isBlank()).toList();
    List<Map<String, Object>> visible = rows.stream().filter(row -> displayArtifact(row, scriptNames)).toList();
    boolean hasRealSurefireReport = visible.stream().anyMatch(row -> !isGeneratedOutputArtifact(str(row.get("fileName"))));
    if (!hasRealSurefireReport) return visible;
    return oneHtmlPdfPair(visible.stream().filter(row -> !isGeneratedOutputArtifact(str(row.get("fileName")))).toList());
  }

  protected List<Map<String, Object>> oneHtmlPdfPair(List<Map<String, Object>> artifacts) {
    List<Map<String, Object>> html = artifacts.stream().filter(row -> "html".equalsIgnoreCase(str(row.get("artifactType")))).toList();
    List<Map<String, Object>> pdf = artifacts.stream().filter(row -> "pdf".equalsIgnoreCase(str(row.get("artifactType")))).toList();
    if (html.size() <= 1 && pdf.size() <= 1) return artifacts;

    Map<String, Object> selectedHtml = null;
    Map<String, Object> selectedPdf = null;
    for (Map<String, Object> candidateHtml : html) {
      String base = artifactBaseName(str(candidateHtml.get("fileName")));
      Map<String, Object> matchingPdf = pdf.stream()
          .filter(row -> artifactBaseName(str(row.get("fileName"))).equalsIgnoreCase(base))
          .findFirst()
          .orElse(null);
      if (matchingPdf != null) {
        selectedHtml = candidateHtml;
        selectedPdf = matchingPdf;
        break;
      }
    }
    if (selectedHtml == null) selectedHtml = html.isEmpty() ? null : html.get(0);
    if (selectedPdf == null) selectedPdf = pdf.isEmpty() ? null : pdf.get(0);

    List<Map<String, Object>> selected = new ArrayList<>();
    if (selectedHtml != null) selected.add(selectedHtml);
    if (selectedPdf != null) selected.add(selectedPdf);
    return selected;
  }

  protected String artifactBaseName(String fileName) {
    String name = Path.of(fileName).getFileName().toString();
    int dot = name.lastIndexOf('.');
    return dot > 0 ? name.substring(0, dot) : name;
  }

  private Map<String,Object> readableArtifact(Auth auth, int id) throws SQLException {
    Map<String, Object> artifact = db.one("SELECT * FROM execution_artifacts WHERE id = ?", id);
    if (artifact == null || artifact.get("storedPath") == null) throw new ApiException(404, "Artifact not found.");
    int script = intValue(artifact.get("scriptId"), 0);
    if (script > 0) requireScriptAccess(auth, script);
    return artifact;
  }

  protected void artifactDownload(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    var artifact = readableArtifact(auth, id);
    String filename = str(artifact.get("fileName")).replaceAll("[\\r\\n\"]", "_");
    ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + filename + "\"");
    serveContent(ex, artifactContent(artifact), firstNonBlank(str(artifact.get("mimeType")), "application/octet-stream"));
  }

  protected void openTrace(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    var artifact = readableArtifact(auth, id);
    if (!"trace".equals(artifact.get("artifactType"))) throw new ApiException(404, "Playwright trace not found.");
    if (!Files.isRegularFile(traceViewerRoot().resolve("index.html")))
      throw new ApiException(503, "Install the Playwright checkout dependencies to use Trace Viewer.");
    Instant now = Instant.now();
    traceTickets.entrySet().removeIf(entry -> !entry.getValue().expires.isAfter(now));
    if (traceTickets.size() >= 1000) throw new ApiException(429, "Too many open traces. Try again shortly.");
    String ticket = java.util.UUID.randomUUID().toString();
    traceTickets.put(ticket, new TraceTicket(id, auth, now.plusSeconds(300)));
    ex.getResponseHeaders().set("Cache-Control", "no-store");
    send(ex, 200, Map.of("path", "/playwright-trace/index.html?trace=/playwright-trace/data/" + ticket + ".zip"));
  }

  private Path traceViewerRoot() {
    return automationWorkspace().resolve("node_modules/playwright-core/lib/vite/traceViewer");
  }

  protected void traceViewer(HttpExchange ex, String resource) throws IOException, SQLException {
    if (resource.matches("data/[0-9a-f-]{36}\\.zip")) {
      String key = resource.substring(5, resource.length() - 4);
      var ticket = traceTickets.get(key);
      if (ticket == null || !ticket.expires.isAfter(Instant.now())) {
        traceTickets.remove(key);
        throw new ApiException(404, "This trace link expired. Reopen it from Run Detail.");
      }
      if (!hasPlatformAccess(ticket.auth.userId, "test-automation", str(ticket.auth.environment)))
        throw new ApiException(403, "You do not have access to Test Automation.");
      var artifact = readableArtifact(ticket.auth, ticket.artifactId);
      if (!"trace".equals(artifact.get("artifactType"))) throw new ApiException(404, "Trace not found.");
      serveContent(ex, artifactContent(artifact), "application/zip");
      return;
    }
    if (!resource.matches("(?:assets/)?[A-Za-z0-9_.-]+\\.(?:html|js|css|svg|png|ttf|woff2?|webmanifest)"))
      throw new ApiException(404, "Viewer asset not found.");
    Path root = traceViewerRoot();
    Path file = root.resolve(resource);
    if (!Files.isRegularFile(file) || !file.toRealPath().startsWith(root.toRealPath()))
      throw new ApiException(404, "Viewer asset not found.");
    String contentType = switch (resource.substring(resource.lastIndexOf('.') + 1)) {
      case "html" -> "text/html; charset=utf-8";
      case "js" -> "text/javascript; charset=utf-8";
      case "css" -> "text/css; charset=utf-8";
      case "svg" -> "image/svg+xml";
      case "png" -> "image/png";
      case "webmanifest" -> "application/manifest+json";
      default -> "application/octet-stream";
    };
    serveContent(ex, Files.readAllBytes(file), contentType);
  }

  private void serveContent(HttpExchange ex, byte[] content, String mime) throws IOException {
    var headers = ex.getResponseHeaders();
    headers.set("Content-Type", mime);
    headers.set("Cache-Control", "no-store");
    headers.set("Referrer-Policy", "no-referrer");
    headers.set("X-Content-Type-Options", "nosniff");
    ex.sendResponseHeaders(200, content.length == 0 ? -1 : content.length);
    try (var response = ex.getResponseBody()) { response.write(content); }
  }

  protected void mailArtifacts(HttpExchange ex, Auth auth) throws IOException, SQLException {
    edit(auth);
    if (!Boolean.parseBoolean(env.value("MAIL_ENABLED", "false"))) throw new ApiException(503, "Mail is disabled.");
    if (env.value("SMTP_HOST", "").isBlank() || env.value("SMTP_USER", "").isBlank() || env.value("SMTP_PASSWORD", "").isBlank()) {
      throw new ApiException(503, "SMTP is not configured.");
    }

    int runId = id(ex.getRequestURI().getPath());
    Map<String, Object> b = body(ex);
    List<String> recipients = stringList(b.get("recipients"));
    List<Integer> artifactIds = intList(b.get("artifactIds"));
    if (recipients.isEmpty()) throw new ApiException(400, "At least one recipient is required.");
    if (artifactIds.isEmpty()) throw new ApiException(400, "Select at least one artifact to attach.");

    List<Map<String, Object>> artifacts = db.rows(
        "SELECT * FROM execution_artifacts WHERE run_id = ? AND id IN (" + placeholders(artifactIds.size()) + ") ORDER BY id",
        prepend(runId, artifactIds).toArray());
    if (artifacts.isEmpty()) throw new ApiException(404, "Selected artifacts were not found for this run.");
    for (var artifact : artifacts) {
      if (Set.of("trace", "failure-screenshot").contains(str(artifact.get("artifactType"))))
        throw new ApiException(400, "Open failure evidence in Run Detail.");
      int scriptId = intValue(artifact.get("scriptId"), 0);
      if (scriptId > 0) requireScriptAccess(auth, scriptId);
    }

    String subject = str(b.getOrDefault("subject", "Noesis artifacts for Run #" + runId));
    String message = str(b.getOrDefault("message", "Please find the selected execution artifacts attached."));
    CompletableFuture.runAsync(() -> {
      try {
        sendMail(recipients, subject, message, artifacts);
        db.update("INSERT INTO app_logs (severity, module, action, status, message, metadata) VALUES ('INFO', 'execution', 'ARTIFACT_MAIL', 'SUCCESS', ?, ?::jsonb)",
            "Execution artifacts mailed successfully.", json(Map.of("runId", runId, "artifactCount", artifacts.size(), "recipientCount", recipients.size())));
      } catch (Exception e) {
        try {
          db.update("INSERT INTO app_logs (severity, module, action, status, message, metadata) VALUES ('ERROR', 'execution', 'ARTIFACT_MAIL', 'FAILED', ?, ?::jsonb)",
              "Execution artifact mail failed: " + e.getMessage(), json(Map.of("runId", runId, "artifactCount", artifacts.size(), "recipientCount", recipients.size())));
        } catch (Exception ignored) {}
      }
    }, executionExecutor);
    send(ex, 202, Map.of("message", "Selected artifacts are being mailed in the background.", "artifactCount", artifacts.size(), "recipientCount", recipients.size()));
  }

  protected void createSchedule(HttpExchange ex, Auth auth) throws IOException, SQLException {
    edit(auth);
    Map<String, Object> b = body(ex);
    List<Integer> scriptIds = intList(b.get("scriptIds"));
    Integer suiteId = intValue(b.get("suiteId"), 0);
    if (suiteId > 0) {
      requireSuiteAccess(auth, suiteId, "This suite contains scenarios not assigned to you.");
      List<Integer> savedIds = suiteScriptIds(suiteId);
      if (savedIds.isEmpty()) throw new ApiException(400, "Choose a suite with runnable scenarios.");
      if (!scriptIds.isEmpty() && !scriptIds.equals(savedIds))
        throw new ApiException(409, "The selected scenarios do not match the saved suite.");
    }
    if (str(b.get("name")).trim().isBlank()) throw new ApiException(400, "Schedule name is required.");
    if (str(b.get("cronExpression")).trim().isBlank() || nextRunAt(str(b.get("cronExpression")), false) == null) throw new ApiException(400, "Invalid cron expression.");
    if (scriptIds.isEmpty() && suiteId <= 0) throw new ApiException(400, "Either script IDs or a suite ID is required.");
    if ("tester".equals(auth.role)) {
      List<Integer> toCheck = new ArrayList<>(scriptIds);
      if (suiteId > 0) toCheck.addAll(suiteScriptIds(suiteId));
      if (!hasAssignedScripts(auth.userId, toCheck)) throw new ApiException(403, "Access denied: One or more scripts in this selection/suite are not assigned to you.");
    }
    boolean oneTime = Boolean.TRUE.equals(b.getOrDefault("isOneTime", false));
    Object nextRunAt = nextRunAt(str(b.get("cronExpression")), oneTime);
    var options = new LinkedHashMap<String, Object>();
    options.put("mode", str(b.getOrDefault("mode", "postExecution")));
    options.put("target", str(b.get("target")));
    options.put("headless", !Boolean.FALSE.equals(b.get("headless")));
    options.put("continueOnFailure", Boolean.TRUE.equals(b.get("continueOnFailure")));
    options.put("parallel", Math.max(1, Math.min(maxParallel(), intValue(b.get("parallel"), 1))));
    var resultMail = resultMail(b.get("resultMail"));
    if (resultMail != null) options.put("resultMail", resultMail);
    Map<String, Object> created = db.one("INSERT INTO scheduled_runs (name, suite_id, script_ids, cron_expression, environment, description, is_one_time, next_run_at, created_by, playwright_options) VALUES (?, ?, ?::jsonb, ?, ?, ?, ?, ?, ?, ?::jsonb) RETURNING *",
        str(b.get("name")).trim(), suiteId > 0 ? suiteId : null, scriptIds.isEmpty() ? null : json(scriptIds), b.get("cronExpression"), b.getOrDefault("environment", "local"), b.get("description"), oneTime, nextRunAt, auth.userId, json(options));
    send(ex, 201, created);
  }

  protected void schedules(HttpExchange ex, Auth auth) throws IOException, SQLException {
    send(ex, 200, db.rows("""
        SELECT sr.*, u.full_name AS created_by_name, (? OR (? AND COALESCE(sr.created_by = ?, FALSE))) AS can_manage
        FROM scheduled_runs sr LEFT JOIN users u ON sr.created_by = u.id ORDER BY sr.created_at DESC
        """, "admin".equals(auth.role), "tester".equals(auth.role), auth.userId));
  }

  /** Administrators manage every schedule. Testers manage the ones they created. */
  private Map<String, Object> manageableSchedule(Auth auth, int id) throws SQLException {
    edit(auth);
    var schedule = db.one("SELECT * FROM scheduled_runs WHERE id = ?", id);
    if (schedule == null) throw new ApiException(404, "Schedule not found.");
    if (!"admin".equals(auth.role) && intValue(schedule.get("createdBy"), 0) != auth.userId)
      throw new ApiException(403, "Only an administrator or the person who created this schedule can change it.");
    return schedule;
  }

  protected void updateSchedule(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    var current = manageableSchedule(auth, id);
    Map<String, Object> b = body(ex);
    String cron = str(b.getOrDefault("cronExpression", current.get("cronExpression")));
    boolean oneTime = Boolean.TRUE.equals(b.getOrDefault("isOneTime", current.get("isOneTime")));
    boolean active = !Boolean.FALSE.equals(b.getOrDefault("isActive", current.get("isActive")));
    boolean timingChanged = b.containsKey("cronExpression") || b.containsKey("isOneTime");
    boolean activated = active && !Boolean.TRUE.equals(current.get("isActive"));
    if (activated && oneTime && !timingChanged && current.get("lastRunAt") != null)
      throw new ApiException(409, "This one-time schedule has already run. Create a new one for another date.");
    // A schedule that was off keeps an old due time, so resuming it must look ahead instead of running at once.
    Object nextRunAt = timingChanged || activated ? nextRunAt(cron, oneTime) : null;
    if ((timingChanged || activated) && nextRunAt == null) throw new ApiException(400, "Invalid cron expression.");
    db.update("UPDATE scheduled_runs SET name = COALESCE(?, name), cron_expression = ?, is_active = ?, environment = COALESCE(?, environment), description = COALESCE(?, description), is_one_time = ?, next_run_at = COALESCE(?, next_run_at) WHERE id = ?",
        b.get("name"), cron, active, b.get("environment"), b.get("description"), oneTime, nextRunAt, id);
    send(ex, 200, message("Schedule updated."));
  }

  protected void deleteSchedule(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    manageableSchedule(auth, id);
    db.update("DELETE FROM scheduled_runs WHERE id = ?", id);
    send(ex, 200, message("Schedule deleted."));
  }

  protected List<Integer> suiteScriptIds(int suiteId) throws SQLException {
    return db.rows("SELECT script_id FROM suite_scripts WHERE suite_id = ? ORDER BY execution_order", suiteId).stream()
        .map(row -> intValue(row.get("scriptId"), 0))
        .filter(id -> id > 0)
        .toList();
  }

  protected void initScheduler() {
    scheduleExecutor.scheduleWithFixedDelay(this::runDueSchedules, 10, 60, TimeUnit.SECONDS);
  }

  protected void shutdownScheduler() {
    shuttingDown = true;
    scheduleExecutor.shutdownNow();
  }

  protected synchronized void runDueSchedules() {
    try {
      startNextQueuedRun();
      for (Map<String, Object> schedule : db.rows("""
          SELECT * FROM scheduled_runs
          WHERE is_active = TRUE AND next_run_at IS NOT NULL AND next_run_at <= NOW()
          ORDER BY next_run_at ASC
          LIMIT 10
          """)) {
        ensurePlaywrightCatalog();
        try { executeScheduledRun(schedule); }
        catch (ApiException invalid) {
          // The tenant, checkout or YAML may be fixed before the next occurrence, so a recurring schedule stays active.
          skipScheduledRun(schedule, invalid.getMessage(), true);
        }
      }
    } catch (Exception e) {
      try { db.update("INSERT INTO app_logs (severity, module, action, status, message) VALUES ('ERROR', 'scheduler', 'SCHEDULE_SCAN', 'FAILED', ?)", e.getMessage()); } catch (Exception ignored) {}
    }
  }

  /** Moves a schedule past the current occurrence. One-time schedules are finished after it. */
  private void advanceSchedule(Map<String, Object> schedule, boolean ran) throws SQLException {
    Object next = Boolean.TRUE.equals(schedule.get("isOneTime")) ? null : nextRunAt(str(schedule.get("cronExpression")), false);
    db.update("UPDATE scheduled_runs SET last_run_at = CASE WHEN ? THEN NOW() ELSE last_run_at END, next_run_at = ?, is_active = ? WHERE id = ?",
        ran, next, next != null, schedule.get("id"));
  }

  private void skipScheduledRun(Map<String, Object> schedule, String reason, boolean notifyOwner) throws IOException, SQLException {
    advanceSchedule(schedule, false);
    if (notifyOwner) logSkippedSchedule(schedule, reason);
    else saveSkipLog(schedule, reason);
  }

  private void logSkippedSchedule(Map<String, Object> schedule, String reason) throws IOException, SQLException {
    saveSkipLog(schedule, reason);
    notifyUser(intValue(schedule.get("createdBy"), 0), "warn", "Scheduled run skipped",
        "\"" + str(schedule.get("name")) + "\" did not run. " + reason, "pi pi-calendar-times", "Schedule", "/runner");
  }

  private void saveSkipLog(Map<String, Object> schedule, String reason) throws IOException, SQLException {
    db.update("INSERT INTO app_logs (severity, module, action, status, message, metadata) VALUES ('WARN', 'scheduler', 'SCHEDULED_RUN_SKIPPED', 'FAILED', ?, ?::jsonb)",
        "Scheduled run \"" + str(schedule.get("name")) + "\" skipped. " + reason, json(Map.of("scheduleId", schedule.get("id"))));
  }

  protected void executeScheduledRun(Map<String, Object> schedule) throws SQLException, IOException {
    int scheduleId = intValue(schedule.get("id"), 0);
    List<Integer> scriptIds = intList(schedule.get("scriptIds"));
    int suiteId = intValue(schedule.get("suiteId"), 0);
    if (scriptIds.isEmpty() && suiteId > 0) scriptIds = suiteScriptIds(suiteId);
    if (scriptIds.isEmpty()) {
      db.update("UPDATE scheduled_runs SET last_run_at = NOW(), next_run_at = NULL, is_active = FALSE WHERE id = ?", scheduleId);
      return;
    }
    String profile = dependencyProfile(suiteId);
    ScriptExecutionPlan plan = resolveScriptExecutionPlan(scriptIds, catalogDependencies(profile));
    if (!plan.missingScriptIds.isEmpty() || plan.orderedScriptIds.isEmpty()) {
      skipScheduledRun(schedule, "Some scripts or prerequisites are missing or inactive.", true);
      return;
    }
    List<Map<String, Object>> scripts = scriptsForExecution(plan.orderedScriptIds);
    String runName = "[Scheduled] " + str(schedule.get("name")) + " - " + Instant.now().toString().replace('T', ' ').substring(0, 19);
    int userId = intValue(schedule.get("createdBy"),0);
    var owner=db.one("select " + TEST_AUTOMATION_ROLE + " as role,u.is_active from users u where u.id=?",userId);
    if(owner==null||!Boolean.TRUE.equals(owner.get("isActive"))
        || !hasPlatformAccess(userId, "test-automation", "")
        || !("admin".equals(owner.get("role"))||"tester".equals(owner.get("role"))&&hasAssignedScripts(userId,plan.orderedScriptIds))) {
      db.update("update scheduled_runs set is_active=false,next_run_at=null where id=?",scheduleId);
      logSkippedSchedule(schedule, "Its owner no longer has access to every scenario, so the schedule was turned off.");
      return;
    }
    if (db.one("SELECT id FROM execution_runs WHERE status IN ('queued','running','paused') AND run_metadata->>'scheduleId'=? LIMIT 1", String.valueOf(scheduleId)) != null) {
      skipScheduledRun(schedule, "The previous run of this schedule has not finished.", false);
      return;
    }
    int runId;
    synchronized(playwrightControls) {
      if(runQueueFull()) return; // Still due, so the next scan tries again.
      var request = new LinkedHashMap<>(schedule);
      if (schedule.get("playwrightOptions") instanceof Map<?,?> options)
        options.forEach((key,value)->request.put(str(key),value));
      request.put("scheduleId", scheduleId);
      runId=startPlaywrightRun(trim(runName, 200),scripts,request,userId,plan,profile,null);
    }
    advanceSchedule(schedule, true);
    db.update("INSERT INTO app_logs (severity, module, action, status, message, metadata) VALUES ('INFO', 'scheduler', 'SCHEDULED_RUN_TRIGGERED', 'SUCCESS', ?, ?::jsonb)",
        "Scheduled run \"" + str(schedule.get("name")) + "\" triggered. Run ID: " + runId, json(Map.of("scheduleId", scheduleId, "runId", runId, "scriptCount", scripts.size())));
  }

}
