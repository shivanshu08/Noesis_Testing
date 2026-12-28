package com.noesis;


import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

class ScriptManagementFeature extends ExecutionSupportFeature {
  private volatile boolean catalogReady;

  protected synchronized Map<String,Object> synchronizePlaywrightCatalog() throws IOException, SQLException {
    Map<String,Object> result=PlaywrightCatalog.synchronize(db,automationWorkspace());
    catalogReady=true;
    return result;
  }

  protected void ensurePlaywrightCatalog() throws IOException, SQLException {
    if (catalogReady) return;
    synchronized(this) { if (!catalogReady) synchronizePlaywrightCatalog(); }
  }

  protected void targets(HttpExchange ex) throws IOException {
    Path directory=automationWorkspace().resolve("yaml-tests/targets");
    List<String> names=new ArrayList<>();
    if(Files.isDirectory(directory)) try(var paths=Files.list(directory)) {
      for(Path file:paths.sorted().toList()) {
        String name=file.getFileName().toString();
        if(!name.matches("[A-Za-z0-9_-]+\\.json") || !Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
        try { if("ready".equals(JSON.readTree(file.toFile()).path("status").asText())) names.add(name.substring(0,name.length()-5)); }
        catch(IOException ignored) { /* An incomplete target cannot be selected. */ }
      }
    }
    send(ex,200,names);
  }

  protected void scripts(HttpExchange ex, Auth auth, Map<String, String> q) throws IOException, SQLException {
    ensurePlaywrightCatalog();
    ensureDependencies();
    List<Object> params = new ArrayList<>();
    StringBuilder sql = new StringBuilder("""
        SELECT s.*, sc.name AS category_name, sc.icon AS category_icon, sc.color AS category_color,
          COALESCE(sa.assigned_user_count, 0)::int AS assigned_user_count,
          COALESCE(sa.assigned_users, '[]'::json) AS assigned_users,
          COALESCE(dep.dependency_count, 0)::int AS dependency_count,
          COALESCE(dep2.dependent_count, 0)::int AS dependent_count,
          COALESCE(dep.dependency_ids, ARRAY[]::int[]) AS dependencies
        FROM scripts s
        JOIN script_categories sc ON s.category_id = sc.id
        LEFT JOIN (
          SELECT sa.script_id, COUNT(u.id)::int assigned_user_count,
            json_agg(json_build_object('id', u.id, 'username', u.username, 'fullName', u.full_name, 'role', u.role) ORDER BY u.username) AS assigned_users
          FROM script_assignments sa JOIN users u ON u.id = sa.user_id
          GROUP BY sa.script_id
        ) sa ON sa.script_id = s.id
        LEFT JOIN (
          SELECT script_id, COUNT(*)::int dependency_count, ARRAY_AGG(dependency_script_id ORDER BY dependency_script_id)::int[] AS dependency_ids
          FROM script_dependencies GROUP BY script_id
        ) dep ON dep.script_id = s.id
        LEFT JOIN (SELECT dependency_script_id, COUNT(*)::int dependent_count FROM script_dependencies GROUP BY dependency_script_id) dep2 ON dep2.dependency_script_id = s.id
        WHERE s.file_path LIKE 'yaml-tests/%' AND LOWER(s.file_path) ~ '[.]ya?ml$'
        """);
    if (q.containsKey("active")) {
      sql.append(" AND s.is_active = ?");
      params.add(Boolean.parseBoolean(q.get("active")));
    } else sql.append(" AND s.is_active = TRUE");
    if (q.containsKey("category")) {
      sql.append(" AND s.category_id = ?");
      params.add(Integer.parseInt(q.get("category")));
    }
    if (q.containsKey("search") && !q.get("search").isBlank()) {
      sql.append(" AND (s.name ILIKE ? OR s.class_name ILIKE ? OR COALESCE(s.description,'') ILIKE ?)");
      String term = "%" + q.get("search") + "%";
      params.add(term); params.add(term); params.add(term);
    }
    if ("tester".equals(auth.role)) {
      sql.append(" AND s.id IN (SELECT script_id FROM script_assignments WHERE user_id = ?)");
      params.add(auth.userId);
    }
    sql.append(" ORDER BY s.name");
    List<Map<String, Object>> rows = db.rows(sql.toString(), params.toArray());
    addFlakyMetrics(rows);
    addLastRunSummaries(rows);
    send(ex, 200, rows);
  }

  protected void categories(HttpExchange ex, Auth auth) throws IOException, SQLException {
    ensurePlaywrightCatalog();
    boolean tester = "tester".equals(auth.role);
    send(ex, 200, db.rows("""
        SELECT sc.*, COALESCE(COUNT(s.id), 0)::int AS script_count
        FROM script_categories sc
        LEFT JOIN scripts s ON s.category_id = sc.id AND s.is_active = TRUE
          """ + (tester ? "AND s.id IN (SELECT script_id FROM script_assignments WHERE user_id = ?) " : "") + """
        GROUP BY sc.id HAVING COUNT(s.id) > 0 ORDER BY sc.sort_order, sc.name
        """, tester ? new Object[]{auth.userId} : new Object[]{}));
  }

  protected void script(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    requireScriptAccess(auth,id);
    Map<String, Object> row = db.one("""
        SELECT s.*, sc.name AS category_name, sc.icon AS category_icon, sc.color AS category_color
        FROM scripts s JOIN script_categories sc ON s.category_id = sc.id WHERE s.id = ?
        """, id);
    if (row == null) throw new ApiException(404, "Script not found.");
    row.put("dependencies", dependencyIds(id));
    row.put("assignedUsers", db.rows("""
        SELECT u.id, u.username, u.full_name FROM script_assignments sa
        JOIN users u ON u.id = sa.user_id WHERE sa.script_id = ? ORDER BY u.username
        """, id));
    send(ex, 200, row);
  }

  protected void updateScript(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    requireScriptAccess(auth,id);
    edit(auth);
    Map<String, Object> b = body(ex);
    db.update("""
        UPDATE scripts SET name = COALESCE(?, name), description = COALESCE(?, description),
          category_id = COALESCE(?, category_id), method_name = COALESCE(?, method_name),
          config_file = COALESCE(?, config_file), tags = COALESCE(?::jsonb, tags),
          is_active = COALESCE(?, is_active), updated_at = NOW() WHERE id = ?
        """, b.get("name"), b.get("description"), b.get("categoryId"), b.get("methodName"), b.get("configFile"),
        b.containsKey("tags") ? json(b.get("tags")) : null, b.get("isActive"), id);
    send(ex, 200, message("Script updated."));
  }

  protected void updateScriptDependencies(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    edit(auth);
    requireScriptAccess(auth, id);
    ensureDependencies();
    List<Integer> ids = intList(body(ex).get("dependencyIds")).stream().filter(dep -> dep != id).distinct().toList();
    if ("tester".equals(auth.role) && !hasAssignedScripts(auth.userId, ids)) {
      throw new ApiException(403, "Access denied: One or more dependency scripts are not assigned to you.");
    }
    if (!ids.isEmpty()) {
      int active = intValue(db.one("SELECT COUNT(*)::int AS count FROM scripts WHERE is_active = TRUE AND id IN (" + placeholders(ids.size()) + ")", ids.toArray()).get("count"), 0);
      if (active != ids.size()) throw new ApiException(400, "Inactive scripts cannot be added as dependencies.");
    }
    List<Integer> cycle = dependencyCycleFor(id, ids);
    if (!cycle.isEmpty()) throw new ApiException(400, "Dependency cycle detected. Remove circular links before saving. Path: " + cycle);
    db.update("DELETE FROM script_dependencies WHERE script_id = ?", id);
    for (Integer dep : ids) if (dep != id) db.update("INSERT INTO script_dependencies (script_id, dependency_script_id) VALUES (?, ?) ON CONFLICT DO NOTHING", id, dep);
    send(ex, 200, Map.of("message", "Script dependencies updated.", "scriptId", id, "dependencyIds", ids));
  }

  protected List<Integer> dependencyCycleFor(int scriptId, List<Integer> proposedDependencies) throws SQLException {
    Map<Integer, List<Integer>> graph = new LinkedHashMap<>();
    for (Map<String, Object> row : db.rows("SELECT script_id, dependency_script_id FROM script_dependencies WHERE script_id <> ?", scriptId)) {
      int from = intValue(row.get("scriptId"), 0);
      int to = intValue(row.get("dependencyScriptId"), 0);
      if (from > 0 && to > 0) graph.computeIfAbsent(from, k -> new ArrayList<>()).add(to);
    }
    graph.put(scriptId, proposedDependencies);
    List<Integer> stack = new ArrayList<>();
    return findDependencyCycle(scriptId, graph, stack, new LinkedHashSet<>());
  }

  protected List<Integer> findDependencyCycle(int node, Map<Integer, List<Integer>> graph, List<Integer> stack, LinkedHashSet<Integer> done) {
    if (stack.contains(node)) {
      List<Integer> cycle = new ArrayList<>(stack.subList(stack.indexOf(node), stack.size()));
      cycle.add(node);
      return cycle;
    }
    if (done.contains(node)) return List.of();
    stack.add(node);
    for (Integer next : graph.getOrDefault(node, List.of())) {
      List<Integer> cycle = findDependencyCycle(next, graph, stack, done);
      if (!cycle.isEmpty()) return cycle;
    }
    stack.remove(stack.size() - 1);
    done.add(node);
    return List.of();
  }

  protected void deleteScript(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    requireScriptAccess(auth,id);
    edit(auth);
    db.update("UPDATE scripts SET is_active = FALSE WHERE id = ?", id);
    send(ex, 200, message("Script deleted."));
  }

  protected void deleteScripts(HttpExchange ex, Auth auth) throws IOException, SQLException {
    edit(auth);
    List<Integer> ids = intList(body(ex).get("ids"));
    if ("tester".equals(auth.role) && !hasAssignedScripts(auth.userId,ids)) throw new ApiException(403,"Unassigned scripts cannot be deleted.");
    if (!ids.isEmpty()) db.update("UPDATE scripts SET is_active = FALSE WHERE id IN (" + placeholders(ids.size()) + ")", ids.toArray());
    send(ex, 200, Map.of("success", true, "deleted", ids.size()));
  }

  protected void syncScripts(HttpExchange ex, Auth auth) throws IOException, SQLException {
    admin(auth);
    send(ex,200,synchronizePlaywrightCatalog());
  }

  protected synchronized void importScript(HttpExchange ex, Auth auth) throws IOException, SQLException {
    edit(auth);
    MultipartFile upload=multipartFile(ex);
    if(upload==null || !upload.fileName.matches("(?i)[a-z0-9][a-z0-9 _.-]{0,155}\\.ya?ml"))
      throw new ApiException(400,"Choose a .yaml or .yml scenario.");
    String source=new String(upload.bytes,StandardCharsets.UTF_8);
    PlaywrightCatalog.document(source);
    ensurePlaywrightCatalog();
    String relative="yaml-tests/noesis-st-scripts/imported/"+upload.fileName;
    Path root=automationWorkspace();
    Path path=root.resolve(relative);
    Path area=root.resolve("yaml-tests/noesis-st-scripts");
    if(!Files.isDirectory(area)||!area.toRealPath().startsWith(root.toRealPath().resolve("yaml-tests"))) throw new ApiException(400,"The ST scenario directory is unavailable.");
    Files.createDirectories(path.getParent());
    if(!path.getParent().toRealPath().equals(area.toRealPath().resolve("imported"))) throw new ApiException(400,"Unexpected import directory.");
    try { Files.writeString(path,source,java.nio.file.StandardOpenOption.CREATE_NEW); }
    catch(java.nio.file.FileAlreadyExistsException e){throw new ApiException(409,"This scenario already exists in the checkout.");}
    try {
      synchronizePlaywrightCatalog();
    } catch (IOException | SQLException e) {Files.deleteIfExists(path); throw e;}
    Map<String,Object> row=db.one("SELECT id,name,class_name,file_path,category_id FROM scripts WHERE class_name=?",relative);
    db.update("UPDATE scripts SET is_active=TRUE, created_by=? WHERE id=?",auth.userId,row.get("id"));
    if("tester".equals(auth.role)) db.update("INSERT INTO script_assignments(user_id,script_id,assigned_by) VALUES(?,?,?) ON CONFLICT DO NOTHING",auth.userId,row.get("id"),auth.userId);
    send(ex,201,Map.of("message","Playwright scenario imported.","action","created","script",row));
  }
  protected void scriptConfiguration(HttpExchange ex, Auth auth, int id) throws IOException, SQLException {
    requireScriptAccess(auth, id);
    Map<String, Object> row = db.one("""
        SELECT s.*, sc.name AS category_name, sc.icon AS category_icon, sc.color AS category_color, u.full_name AS created_by_name
        FROM scripts s
        JOIN script_categories sc ON s.category_id = sc.id
        LEFT JOIN users u ON u.id = s.created_by
        WHERE s.id = ?
        """, id);
    if (row == null) throw new ApiException(404, "Script not found.");
    Path path = resolveScriptPath(row.get("filePath"));
    boolean sourceAvailable = Files.exists(path) && Files.isRegularFile(path);
    List<String> lines = sourceAvailable ? Files.readAllLines(path) : List.of();
    String source = String.join("\n", lines);
    Map<String,Object> yaml = new LinkedHashMap<>();
    List<String> steps=new ArrayList<>();
    String sourceError=sourceAvailable?null:"Scenario is unavailable in the current checkout.";
    if(sourceAvailable) {
      try {
        List<?> raw=(List<?>)PlaywrightCatalog.document(source).get("steps");
        for(Object item:raw) {
          String name=item instanceof Map<?,?> m ? str(m.get("name")) : "";
          steps.add(name.isBlank()?"Step "+(steps.size()+1):name);
        }
      } catch(ApiException e) {sourceError=e.getMessage();}
    }
    yaml.put("stepNames",steps);
    yaml.put("steps",steps);
    yaml.put("previewLines",lines.stream().limit(80).toList());
    yaml.put("lineCount",lines.size());
    yaml.put("fileSizeBytes",sourceAvailable?Files.size(path):0);
    yaml.put("lastModifiedAt",sourceAvailable?Files.getLastModifiedTime(path).toInstant().toString():null);
    yaml.put("sourceAvailable",sourceAvailable);
    yaml.put("sourceReadError",sourceError);
    row.put("resolvedFilePath",path.toString());
    row.put("createdBy",row.get("createdByName"));     Map<String, Object> execution = scriptExecutionSummary(id);
    Map<String, List<Map<String, Object>>> resources = scriptResources(row, path, source);
    List<Map<String, Object>> editableFiles = editableFiles(resources, path, sourceAvailable);
    send(ex, 200, Map.of(
        "script", row,
        "yaml", yaml,
        "resources", resources,
        "editableFiles", editableFiles,
        "execution", execution,
        "recentFileChanges", List.of(),
        "artifacts", scriptArtifacts(id),
        "generatedAt", Instant.now().toString()));
  }

  protected Map<String, Object> scriptExecutionSummary(int scriptId) throws SQLException {
    Map<String, Object> summary = db.one("""
        SELECT
          COUNT(*)::int AS total_runs,
          COUNT(*) FILTER (WHERE eres.status = 'passed')::int AS passed_runs,
          COUNT(*) FILTER (WHERE eres.status = 'failed')::int AS failed_runs,
          COUNT(*) FILTER (WHERE eres.status = 'error')::int AS error_runs,
          COUNT(*) FILTER (WHERE eres.status = 'skipped')::int AS skipped_runs,
          ROUND(AVG(NULLIF(eres.duration_ms, 0)))::bigint AS average_script_duration_ms,
          COUNT(DISTINCT er.triggered_by)::int AS unique_executors
        FROM execution_results eres
        JOIN execution_runs er ON er.id = eres.run_id
        WHERE eres.script_id = ?
        """, scriptId);
    int total = intValue(summary.get("totalRuns"), 0);
    int passed = intValue(summary.get("passedRuns"), 0);
    int skipped = intValue(summary.get("skippedRuns"), 0);
    List<Map<String, Object>> recentRuns = db.rows("""
        SELECT
          er.id AS run_id,
          er.id,
          er.run_name,
          er.status AS run_status,
          eres.status AS result_status,
          er.environment,
          er.run_metadata,
          er.started_at,
          er.completed_at,
          er.duration_ms AS run_duration_ms,
          eres.duration_ms AS script_duration_ms,
          COALESCE(u.full_name, u.username, 'System') AS triggered_by
        FROM execution_results eres
        JOIN execution_runs er ON er.id = eres.run_id
        LEFT JOIN users u ON u.id = er.triggered_by
        WHERE eres.script_id = ?
        ORDER BY er.started_at DESC NULLS LAST, er.created_at DESC
        LIMIT 15
        """, scriptId);
    for (Map<String, Object> run : recentRuns) {
      run.put("runMetadata", enrichRunMetadata(run));
      run.remove("id");
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("totalRuns", total);
    out.put("passedRuns", passed);
    out.put("failedRuns", intValue(summary.get("failedRuns"), 0));
    out.put("errorRuns", intValue(summary.get("errorRuns"), 0));
    out.put("skippedRuns", skipped);
    out.put("passRate", percent(passed, total));
    out.put("stabilityScore", total > 0 ? percent(passed + (skipped * 0.25), total) : 0);
    out.put("uniqueExecutors", intValue(summary.get("uniqueExecutors"), 0));
    out.put("averageScriptDurationMs", summary.get("averageScriptDurationMs"));
    out.put("lastRun", recentRuns.isEmpty() ? null : recentRuns.get(0));
    out.put("recentRuns", recentRuns);
    return out;
  }

  protected void addFlakyMetrics(List<Map<String, Object>> scripts) throws SQLException {
    List<Integer> ids = scripts.stream()
        .map(row -> metricScriptId(row))
        .filter(id -> id > 0)
        .distinct()
        .toList();
    if (ids.isEmpty()) return;

    List<Map<String, Object>> rows = db.rows("""
        SELECT script_id, status
        FROM (
          SELECT
            eres.script_id,
            eres.status::text AS status,
            ROW_NUMBER() OVER (
              PARTITION BY eres.script_id
              ORDER BY COALESCE(eres.completed_at, er.completed_at, er.started_at, er.created_at) DESC, eres.id DESC
            ) AS rn
          FROM execution_results eres
          JOIN execution_runs er ON er.id = eres.run_id
          WHERE eres.script_id IN (""" + placeholders(ids.size()) + """
            ) AND eres.status IN ('passed'::result_status, 'failed'::result_status, 'error'::result_status)
        ) recent
        WHERE rn <= 10
        ORDER BY script_id, rn
        """, ids.toArray());

    Map<Integer, List<String>> statusesByScript = new LinkedHashMap<>();
    for (Map<String, Object> row : rows) {
      int scriptId = intValue(row.get("scriptId"), 0);
      if (scriptId <= 0) continue;
      statusesByScript.computeIfAbsent(scriptId, ignored -> new ArrayList<>()).add(str(row.get("status")).toLowerCase(Locale.ROOT));
    }

    for (Map<String, Object> script : scripts) {
      int scriptId = metricScriptId(script);
      List<String> statuses = statusesByScript.getOrDefault(scriptId, List.of());
      int total = statuses.size();
      int passed = (int) statuses.stream().filter("passed"::equals).count();
      int failed = (int) statuses.stream().filter(status -> "failed".equals(status) || "error".equals(status)).count();
      int transitions = 0;
      String previous = "";
      for (String status : statuses) {
        String bucket = "passed".equals(status) ? "passed" : "failed";
        if (!previous.isBlank() && !previous.equals(bucket)) transitions++;
        previous = bucket;
      }
      int failureRate = percent(failed, total);
      boolean flaky = total >= 4 && passed > 0 && failed > 0 && (transitions >= 2 || (failureRate >= 20 && failureRate <= 80));
      script.put("recentRunCount", total);
      script.put("recentPassedCount", passed);
      script.put("recentFailedCount", failed);
      script.put("recentFailureRate", failureRate);
      script.put("flakyScore", flaky ? Math.min(100, (transitions * 20) + Math.abs(50 - Math.abs(50 - failureRate))) : 0);
      script.put("isFlaky", flaky);
    }
  }

  protected void addLastRunSummaries(List<Map<String, Object>> scripts) throws SQLException {
    List<Integer> ids = scripts.stream()
        .map(row -> metricScriptId(row))
        .filter(id -> id > 0)
        .distinct()
        .toList();
    if (ids.isEmpty()) return;

    List<Map<String, Object>> rows = db.rows("""
        SELECT script_id, status, completed_at, started_at, created_at
        FROM (
          SELECT
            eres.script_id,
            eres.status::text AS status,
            er.completed_at,
            er.started_at,
            er.created_at,
            ROW_NUMBER() OVER (
              PARTITION BY eres.script_id
              ORDER BY COALESCE(eres.completed_at, er.completed_at, er.started_at, er.created_at) DESC, eres.id DESC
            ) AS rn
          FROM execution_results eres
          JOIN execution_runs er ON er.id = eres.run_id
          WHERE eres.script_id IN (""" + placeholders(ids.size()) + """
            ) AND eres.status IN ('passed'::result_status, 'failed'::result_status, 'error'::result_status, 'skipped'::result_status)
        ) recent
        WHERE rn = 1
        """, ids.toArray());

    Map<Integer, Map<String, Object>> byScript = new LinkedHashMap<>();
    for (Map<String, Object> row : rows) byScript.put(intValue(row.get("scriptId"), 0), row);
    for (Map<String, Object> script : scripts) {
      Map<String, Object> last = byScript.get(metricScriptId(script));
      if (last == null) continue;
      script.put("lastRunStatus", last.get("status"));
      script.put("lastRunAt", firstNonBlank(str(last.get("completedAt")), str(last.get("startedAt")), str(last.get("createdAt"))));
    }
  }

  protected int metricScriptId(Map<String, Object> row) {
    int scriptId = intValue(row.get("scriptId"), 0);
    return scriptId > 0 ? scriptId : intValue(row.get("id"), 0);
  }

  protected int percent(double numerator, double denominator) {
    if (denominator <= 0) return 0;
    return (int) Math.round((numerator / denominator) * 100.0);
  }

  protected List<Map<String, Object>> scriptArtifacts(int scriptId) throws SQLException {
    return db.rows("""
        SELECT
          ea.id, ea.run_id, ea.artifact_type, ea.file_name, ea.stored_path, ea.file_size_bytes, ea.mime_type,
          ea.created_at, er.run_name, er.status AS run_status, er.started_at AS run_started_at
        FROM execution_artifacts ea
        LEFT JOIN execution_runs er ON er.id = ea.run_id
        WHERE ea.script_id = ?
        ORDER BY ea.created_at DESC
        LIMIT 30
        """, scriptId);
  }

  protected Map<String,List<Map<String,Object>>> scriptResources(Map<String,Object> script,Path path,String source) throws IOException {
    List<Map<String,Object>> yamlFiles=new ArrayList<>(), jsonFiles=new ArrayList<>(), attachments=new ArrayList<>();
    yamlFiles.add(resource("scenario",path.getFileName().toString(),path,Files.isRegularFile(path),"Scenario YAML"));
    if(!source.isBlank()) {
      Map<?,?> document;
      try {document=PlaywrightCatalog.document(source);}
      catch(ApiException e){document=Map.of();} // Keep malformed source available for correction.
      if(document.get("dataFiles") instanceof List<?> data) {
        for(Object item:data) if(item instanceof String ref && ref.toLowerCase(Locale.ROOT).endsWith(".json")) {
          Path dataFile=resourcePath(path,ref);
          if (dataFile!=null && !allowedDataFile(dataFile,path)) dataFile=null;
          jsonFiles.add(resource("json",ref,dataFile,dataFile!=null,"Scenario data"));
          if(dataFile!=null) {
            try {collectReferences(JSON.readValue(Files.readString(dataFile),ANY),"",dataFile,yamlFiles,attachments,false);}
            catch(com.fasterxml.jackson.core.JsonProcessingException ignored){ /* Invalid data can be repaired in the editor. */ }
          }
        }
      }
      collectReferences(document,"",path,yamlFiles,attachments,true);
    }
    return Map.of("yamlFiles",dedupeResources(yamlFiles),"jsonFiles",dedupeResources(jsonFiles),"attachments",dedupeResources(attachments),"dataFiles",List.of());
  }

  private Path resourcePath(Path context,String reference) throws IOException {
    if(reference.isBlank() || reference.length()>1024 || reference.contains("${") || reference.contains("://")) return null;
    Path raw;
    try {raw=Path.of(reference.replace('\\','/'));} catch(java.nio.file.InvalidPathException e){return null;}
    Path root=automationWorkspace().toRealPath(), base=root.resolve("yaml-tests");
    for(Path candidate:List.of(context.getParent().resolve(raw).normalize(),root.resolve(raw).normalize())) {
      if(!candidate.toAbsolutePath().startsWith(base) || !Files.isRegularFile(candidate,java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
      Path real=candidate.toRealPath();
      if(real.startsWith(base)) return real;
    }
    return null;
  }

  private boolean allowedDataFile(Path file,Path scenario) throws IOException {
    Path yaml=automationWorkspace().toRealPath().resolve("yaml-tests");
    return file.startsWith(yaml.resolve("data")) || file.getParent().equals(scenario.getParent().toRealPath());
  }

  private void collectReferences(Object value,String key,Path context,List<Map<String,Object>> yaml,List<Map<String,Object>> attachments,boolean scenario) throws IOException {
    if(value instanceof Map<?,?> map) {
      for(var entry:map.entrySet()) collectReferences(entry.getValue(),str(entry.getKey()),context,yaml,attachments,scenario);
    } else if(value instanceof List<?> items) {
      for(Object item:items) collectReferences(item,key,context,yaml,attachments,scenario);
    } else if(value instanceof String ref) {
      if(scenario && key.equals("runScript") && ref.matches("(?i).*\\.ya?ml")) {
        Path child=resourcePath(context,ref);
        yaml.add(resource("reusable",ref,child,child!=null,"Referenced YAML"));
      } else if(ref.toLowerCase(Locale.ROOT).contains("script-files/") || ref.toLowerCase(Locale.ROOT).contains("script-files\\")) {
        Path file=resourcePath(context,ref);
        if(file!=null && file.startsWith(automationWorkspace().toRealPath().resolve("yaml-tests/script-files")))
          attachments.add(resource("attachment",ref,file,true,"Scenario attachment"));
      }
    }
  }

  protected List<Map<String,Object>> editableFiles(Map<String,List<Map<String,Object>>> resources,Path scriptPath,boolean scriptExists) {
    List<Map<String,Object>> files=new ArrayList<>();
    if(scriptExists) files.add(editableFile(scriptPath,"yaml",scriptPath.getFileName().toString(),"scenario"));
    for(var item:resources.get("jsonFiles")) {
      if(Boolean.TRUE.equals(item.get("existsOnDisk"))) files.add(editableFile(Path.of(str(item.get("resolvedPath"))),"json",str(item.get("reference")),"data"));
    }
    return files;
  }
  protected Map<String, Object> editableFile(Path path, String fileType, String reference, String sourceType) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("path", path.toString());
    out.put("fileType", fileType);
    out.put("reference", reference);
    out.put("sourceType", sourceType);
    out.put("existsOnDisk", Files.exists(path));
    try {
      out.put("fileSizeBytes", Files.size(path));
      out.put("lastModifiedAt", Files.getLastModifiedTime(path).toInstant().toString());
    } catch (Exception ignored) {}
    return out;
  }

  protected Map<String, Object> resource(String type, String reference, Path resolved, boolean exists, String logicalName) {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("type", type);
    out.put("reference", reference);
    out.put("resolvedPath", resolved == null ? null : resolved.toString());
    out.put("existsOnDisk", exists);
    out.put("sourceKind", "parser");
    out.put("metadata", Map.of("logicalName", logicalName));
    return out;
  }

  protected List<Map<String, Object>> dedupeResources(List<Map<String, Object>> resources) {
    Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
    for (Map<String, Object> resource : resources) {
      String key = firstNonBlank(str(resource.get("resolvedPath")), str(resource.get("reference"))).toLowerCase(Locale.ROOT);
      if (!key.isBlank()) byKey.putIfAbsent(key, resource);
    }
    return new ArrayList<>(byKey.values());
  }

  protected Path authorizedFile(Auth auth,int scriptId,String requested,boolean attachment) throws IOException,SQLException {
    requireScriptAccess(auth,scriptId);
    Map<String,Object> script=db.one("SELECT file_path FROM scripts WHERE id=?",scriptId);
    if(script==null) throw new ApiException(404,"Scenario not found.");
    Path source=resolveScriptPath(script.get("filePath"));
    if(!Files.isRegularFile(source)) throw new ApiException(404,"Scenario file not found.");
    Path request=Path.of(requested).toAbsolutePath().normalize();
    if(!attachment && Files.isRegularFile(request) && Files.isSameFile(source,request)) return source.toRealPath();
    Map<String,List<Map<String,Object>>> resources=scriptResources(script,source,Files.readString(source));
    for(var item:resources.get(attachment?"attachments":"jsonFiles")){
      if(Boolean.TRUE.equals(item.get("existsOnDisk")) && Files.exists(request)
          && Files.isSameFile(request,Path.of(str(item.get("resolvedPath"))))) return request.toRealPath();
    }
    throw new ApiException(403,"This file does not belong to the selected scenario.");
  }

  protected void fileContent(HttpExchange ex,Auth auth,int id,Map<String,String> q) throws IOException,SQLException {
    Path path=authorizedFile(auth,id,q.getOrDefault("path",""),false);
    send(ex,200,Map.of("path",path.toString(),"fileName",path.getFileName().toString(),"fileType",PlaywrightCatalog.yaml(path)?"yaml":"json",
      "fileSizeBytes",Files.size(path),"lastModifiedAt",Files.getLastModifiedTime(path).toInstant().toString(),"content",Files.readString(path)));
  }

  protected void updateFile(HttpExchange ex,Auth auth,int scriptId) throws IOException,SQLException {
    edit(auth);
    Map<String,Object> b=body(ex);
    synchronized(playwrightControls) {
      Path path=authorizedFile(auth,scriptId,str(b.get("path")),false);
      String before=Files.readString(path),content=str(b.get("content"));
      if(b.get("lastModifiedAt")!=null && !Files.getLastModifiedTime(path).toInstant().equals(Instant.parse(str(b.get("lastModifiedAt")))))
        throw new ApiException(409,"This file changed after it was opened. Reload it before saving.");
      boolean yaml=PlaywrightCatalog.yaml(path);
      if(yaml) PlaywrightCatalog.document(content);
      else {
        try { if(JSON.readTree(content)==null || !JSON.readTree(content).isObject()) throw new ApiException(400,"Scenario data must be a JSON object."); }
        catch(com.fasterxml.jackson.core.JsonProcessingException e) {throw new ApiException(400,"Invalid JSON.");}
      }
      validatePlaywrightEdit(path,content);
      var summary=changeSummary(before,content);
      if(!before.equals(content)){
        Path temp=Files.createTempFile(path.getParent(),".manager-", ".tmp");
        try(var connection=db.connection()) {
          connection.setAutoCommit(false);
          try(var change=connection.prepareStatement("""
              INSERT INTO script_configuration_changes
                (script_id,file_path,file_name,file_type,changed_by,changed_by_user_id,change_summary,previous_content,updated_content)
              VALUES (?,?,?,?,?,?,?::jsonb,?,?)
              """)){
            change.setInt(1,scriptId);change.setString(2,path.toString());change.setString(3,path.getFileName().toString());change.setString(4,yaml?"yaml":"json");
            change.setString(5,auth.username);change.setInt(6,auth.userId);change.setString(7,json(summary));change.setString(8,before);change.setString(9,content);
            change.executeUpdate();
            Files.writeString(temp,content);
            Files.move(temp,path,java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            connection.commit();
          } catch(Exception e){connection.rollback();throw e;}
        } finally {Files.deleteIfExists(temp);}
      }
      send(ex,200,Map.of("message",before.equals(content)?"No changes detected.":"File updated successfully.","changed",!before.equals(content),
        "changeSummary",summary,"file",editableFile(path,yaml?"yaml":"json",path.getFileName().toString(),yaml?"scenario":"data")));
    }
  }
  protected void configurationChanges(HttpExchange ex, Auth auth, int scriptId, Map<String, String> q) throws IOException, SQLException {
    requireScriptAccess(auth, scriptId);
    int limit = Math.max(1, Math.min(100, intValue(q.get("limit"), 40)));
    send(ex, 200, db.rows("""
        SELECT id, script_id, file_path, file_name, file_type, changed_by, changed_at, change_summary
        FROM script_configuration_changes
        WHERE script_id = ?
        ORDER BY changed_at DESC, id DESC
        LIMIT ?
        """, scriptId, limit));
  }

  protected void configurationChange(HttpExchange ex, Auth auth, int scriptId, int changeId) throws IOException, SQLException {
    requireScriptAccess(auth, scriptId);
    Map<String, Object> row = db.one("""
        SELECT id, script_id, file_path, file_name, file_type, changed_by, changed_at, change_summary, previous_content, updated_content
        FROM script_configuration_changes
        WHERE script_id = ? AND id = ?
        """, scriptId, changeId);
    if (row == null) throw new ApiException(404, "Change not found.");
    send(ex, 200, row);
  }

  protected Map<String, Object> changeSummary(String before, String after) {
    String[] beforeLines = splitLines(before);
    String[] afterLines = splitLines(after);
    int max = Math.max(beforeLines.length, afterLines.length);
    int modified = 0, added = 0, removed = 0;
    List<Map<String, Object>> preview = new ArrayList<>();
    for (int i = 0; i < max; i++) {
      String oldLine = i < beforeLines.length ? beforeLines[i] : null;
      String newLine = i < afterLines.length ? afterLines[i] : null;
      if (oldLine != null && newLine != null && oldLine.equals(newLine)) continue;
      String kind;
      if (oldLine == null) { kind = "added"; added++; }
      else if (newLine == null) { kind = "removed"; removed++; }
      else { kind = "modified"; modified++; }
      if (preview.size() < 20) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("line", i + 1);
        entry.put("beforeLine", oldLine == null ? null : i + 1);
        entry.put("afterLine", newLine == null ? null : i + 1);
        entry.put("before", oldLine == null ? "" : oldLine);
        entry.put("after", newLine == null ? "" : newLine);
        entry.put("kind", kind);
        preview.add(entry);
      }
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("changedLines", modified + added + removed);
    out.put("modifiedLines", modified);
    out.put("addedLines", added);
    out.put("removedLines", removed);
    out.put("beforeLineCount", beforeLines.length);
    out.put("afterLineCount", afterLines.length);
    out.put("algorithmVersion", 1);
    out.put("isApproximate", false);
    out.put("preview", preview);
    if (!preview.isEmpty()) out.put("primaryChange", preview.get(0));
    return out;
  }

  private String[] splitLines(String value) {
    if (value == null || value.isEmpty()) return new String[0];
    return value.split("\\R", -1);
  }

  protected void attachment(HttpExchange ex,Auth auth,int scriptId,Map<String,String> q) throws IOException,SQLException {
    Path file=authorizedFile(auth,scriptId,q.getOrDefault("path",""),true);
    ex.getResponseHeaders().add("Content-Disposition","attachment; filename=\""+file.getFileName().toString().replace("\"","")+"\"");
    ex.getResponseHeaders().add("X-Content-Type-Options","nosniff");
    sendBytes(ex,200,Files.readAllBytes(file));
  }
  protected void assignments(HttpExchange ex, Auth auth) throws IOException, SQLException {
    admin(auth);
    List<Map<String, Object>> users = db.rows("""
        SELECT u.id AS user_id, u.username, u.full_name, 'tester' AS role
        FROM users u
        WHERE %s = 'tester'
        ORDER BY u.username
        """.formatted(TEST_AUTOMATION_ROLE));
    for (Map<String, Object> user : users) {
      user.put("assignments", db.rows("""
          SELECT sa.script_id, s.name AS script_name, sa.assigned_at, ab.full_name AS assigned_by_name
          FROM script_assignments sa JOIN scripts s ON s.id = sa.script_id
          LEFT JOIN users ab ON ab.id = sa.assigned_by
          WHERE sa.user_id = ? ORDER BY s.name
          """, user.get("userId")));
    }
    send(ex, 200, users);
  }

  protected void userAssignments(HttpExchange ex, Auth auth, int userId) throws IOException, SQLException {
    admin(auth);
    send(ex, 200, Map.of("userId", userId, "scriptIds", db.rows("SELECT script_id FROM script_assignments WHERE user_id = ? ORDER BY script_id", userId).stream().map(r -> r.get("scriptId")).toList()));
  }

  protected void updateAssignments(HttpExchange ex, Auth auth, int userId) throws IOException, SQLException {
    admin(auth);
    List<Integer> ids = intList(body(ex).get("scriptIds"));
    db.update("DELETE FROM script_assignments WHERE user_id = ?", userId);
    for (Integer sid : ids) db.update("INSERT INTO script_assignments (user_id, script_id, assigned_by) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", userId, sid, auth.userId);
    send(ex, 200, Map.of("success", true, "userId", userId, "assignedCount", ids.size()));
  }

}
