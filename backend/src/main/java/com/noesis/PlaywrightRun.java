package com.noesis;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Owns the live browser process and the ordered scripts of one Manager execution. */
final class PlaywrightRun {
  private final ExecutionSupportFeature api;
  final int id;
  private final String name;
  private final int userId;
  private final Path root;
  private final Map<String,Object> options;
  private final List<Map<String,Object>> scripts;
  private final Map<Integer,List<Integer>> dependencies;
  private PlaywrightCheckpoint checkpoint;
  private Process process;
  private boolean stopped;
  private int scriptId;
  private String previousProgress = "";

  PlaywrightRun(ExecutionSupportFeature api,int id,String name,int userId,Path root,Map<String,Object> options,List<Map<String,Object>> scripts,
      Map<Integer,List<Integer>> dependencies) {
    this.api=api; this.id=id; this.name=name; this.userId=userId; this.root=root; this.options=options; this.scripts=scripts;
    this.dependencies = dependencies;
  }

  static String fingerprint(String source) {
    try {
      return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
          .digest(source.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  static Path file(Path root, Map<String,Object> script) throws IOException {
    String relative=Objects.toString(script.get("filePath"),"").replace('\\','/');
    if(!relative.matches("yaml-tests/(noesis-st-scripts|scenarios|reusable-yaml-scripts|audit-trail-script)/.+\\.ya?ml"))
      throw new BackendSupport.ApiException(400,"Only indexed Playwright YAML scenarios can run. Refresh the script catalog.");
    Path path=root.resolve(relative).normalize();
    if(!path.startsWith(root.resolve("yaml-tests")) || !Files.isRegularFile(path) || !path.equals(path.toRealPath()))
      throw new BackendSupport.ApiException(400,"Scenario file unavailable: "+relative);
    return path;
  }

  void execute() {
    Set<Integer> unsuccessful = new HashSet<>();
    try {
      for(Map<String,Object> script:scripts) {
        synchronized(api.playwrightControls) {
          if(stopped) break;
          scriptId = ((Number) script.get("id")).intValue();
          var blocker = dependencies.getOrDefault(scriptId, List.of()).stream().filter(unsuccessful::contains).findFirst();
          if (blocker.isPresent()) {
            String reason = "Blocked by prerequisite scenario #" + blocker.get() + ".";
            api.db.update("""
                update execution_results set status='skipped',completed_at=now(),blocked_by_script_id=?,error_message=?
                where run_id=? and script_id=?
                """, blocker.get(), reason, id, scriptId);
            api.logExecution(id, "WARN", script.get("name") + ": " + reason);
            unsuccessful.add(scriptId);
            continue;
          }
        }
        if (!executeScript(script)) unsuccessful.add(scriptId);
      }
    } catch(Exception e) {
      synchronized(api.playwrightControls) {
        terminate();
        if(!stopped) {
          try {
            String reason=Objects.toString(e.getMessage(),e.getClass().getSimpleName());
            api.logExecution(id,"ERROR","Execution error: "+reason);
            api.db.update("update execution_results set status='error',error_message=?,completed_at=now() where run_id=? and script_id=? and status in ('running','paused','queued')",reason,id,scriptId);
            api.db.update("update execution_results set status='skipped',completed_at=now() where run_id=? and status='queued'",id);
          } catch(SQLException dbError){dbError.printStackTrace();}
        }
      }
    } finally {
      synchronized(api.playwrightControls) {
        try {
          terminate();
          if (checkpoint!=null) checkpoint.cleanup();
          api.activeProcesses.remove(id);
          if(stopped) api.db.update("update execution_results set status='skipped',completed_at=now() where run_id=? and status in ('running','paused','queued')",id);
          finish();
        } catch(Exception e){e.printStackTrace();}
        finally {
          api.playwrightControls.remove(id);
          api.startNextQueuedRun();
        }
      }
    }
  }

  private boolean executeScript(Map<String,Object> script) throws Exception {
    final Process child;
    synchronized(api.playwrightControls) {
      if(stopped) return false;
      scriptId=((Number)script.get("id")).intValue();
      Path path=file(root,script);
      Path runner=root.resolve("dist/src/runtime/yaml-test-runner.js");
      Path archive=api.playwrightReports(id);
      Files.createDirectories(archive);
      String yaml = Files.readString(path);
      checkpoint=new PlaywrightCheckpoint(runner,path,path.toString(),yaml,archive,id,(String)options.get("mode"));
      List<String> command=new ArrayList<>(List.of("node",runner.toString(),root.relativize(path).toString(),(String)options.get("mode")));
      if(Boolean.TRUE.equals(options.get("headless"))) command.add("--headless");
      if(Boolean.TRUE.equals(options.get("continueOnFailure"))) command.add("--continue-on-failure");
      String target=(String)options.get("target");
      if(!target.isEmpty()) {command.add("--target");command.add(target);}
      ProcessBuilder builder=new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true);
      PlaywrightPreflight.sanitize(builder);
      String browsersPath = api.env.value("PLAYWRIGHT_BROWSERS_PATH","");
      if(!browsersPath.isBlank()) builder.environment().put("PLAYWRIGHT_BROWSERS_PATH",browsersPath);
      checkpoint.configure(builder);
      metadata(Map.of("activeScriptId",scriptId,"activeScriptName",script.get("name"),"pauseSupported",checkpoint.supported,
          "pauseRequested",false,"checkpoint",Map.of(),"command",String.join(" ",command)));
      api.db.update("update execution_results set status='running',started_at=now(),yaml_hash=? where run_id=? and script_id=?",
          fingerprint(yaml),id,scriptId);
      api.logExecution(id,"INFO","Starting Playwright scenario "+script.get("filePath"));
      process=builder.start(); child=process;
      api.activeProcesses.put(id,child); previousProgress="";
    }
    StringBuilder tail=new StringBuilder();
    String[] evidence={null};
    CompletableFuture<Void> output=CompletableFuture.runAsync(()->{
      try(var reader=new BufferedReader(new InputStreamReader(child.getInputStream(),StandardCharsets.UTF_8))) {
        String line;
        while((line=reader.readLine())!=null) {
          api.logExecution(id,api.severity(line),line);
          if(evidence[0]==null && line.startsWith("Evidence: ")) evidence[0]=line.substring(10).strip().replace('\\','/');
          tail.append(line).append('\n');
          if(tail.length()>128*1024) tail.delete(0,tail.length()-96*1024);
        }
      } catch(Exception e) {throw new CompletionException(e);}
    },api.executionExecutor);
    long budget=TimeUnit.MINUTES.toNanos(Math.max(1,api.env.intValue("EXECUTION_TIMEOUT_MINUTES",90)));
    long tick=System.nanoTime();
    while(!child.waitFor(250,TimeUnit.MILLISECONDS)) {
      synchronized(api.playwrightControls) {
        if(stopped) {terminate(); break;}
        if(output.isCompletedExceptionally()) output.join();
        boolean paused=publishProgress();
        long now=System.nanoTime();
        if(!paused) budget-=now-tick;
        tick=now;
        if(budget<=0) {terminate();throw new IOException("Playwright scenario timed out");}
      }
    }
    output.get(30,TimeUnit.SECONDS);
    synchronized(api.playwrightControls) {
      if(stopped) return false;
      publishProgress();
      int exit=child.exitValue();
      String status=exit==0?"passed":"failed";
      var detail = BackendSupport.JSON.createObjectNode();
      if (exit != 0) {
        try { detail = archiveFailure(evidence[0]); }
        catch(Exception failure){api.logExecution(id,"WARN","Could not archive Playwright failure evidence.");}
      }
      String fallback = ExecutionFeature.extractFailureLine(tail.toString().replaceAll("\\x1B\\[[;\\d]*m", ""));
      String error = detail.path("message").asText();
      if (error.isBlank()) error = fallback.isBlank() ? "Playwright exited with code " + exit : fallback;
      api.db.update("""
          update execution_results set status=?::result_status,completed_at=now(),
          duration_ms=(extract(epoch from (now()-started_at))*1000)::bigint,log_output=?,error_message=?,failure_details=?::jsonb
          where run_id=? and script_id=?
          """,status,tail.toString(),exit==0?null:api.trim(error, 3000),detail.isEmpty()?null:detail.toString(),id,scriptId);
      api.logExecution(id,exit==0?"INFO":"ERROR","Scenario "+script.get("name")+" "+status+" (exit "+exit+")");
      try {archiveEvidence(evidence[0]);}
      catch(Exception e){api.logExecution(id,"WARN","Report archive failed: "+e.getMessage());}
      checkpoint.cleanup(); checkpoint=null; process=null; api.activeProcesses.remove(id);
      return exit==0;
    }
  }

  private boolean publishProgress() throws IOException,SQLException {
    JsonNode state=checkpoint.state();
    String snapshot=state.toString();
    boolean paused=checkpoint.paused(state);
    if(!previousProgress.equals(snapshot)) {
      previousProgress=snapshot;
      if(state.isObject()) ((com.fasterxml.jackson.databind.node.ObjectNode)state).remove("request");
      metadata(Map.of("checkpoint",state,"pauseRequested","pausing".equals(checkpoint.status(state))));
      if(paused) {
        api.db.update("update execution_runs set status='paused' where id=?",id);
        api.db.update("update execution_results set status='paused' where run_id=? and script_id=?",id,scriptId);
        api.logExecution(id,"INFO","Paused before step "+state.path("step").asInt()+": "+state.path("name").asText());
      }
    }
    return paused;
  }

  private Path evidenceDirectory(String relative) throws IOException {
    if(relative==null||!relative.matches("(?:\\./)?evidence/[A-Za-z0-9_-]+")) return null;
    Path dir=root.resolve(relative).normalize();
    return Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS) && dir.toRealPath().getParent().equals(root.resolve("evidence")) ? dir : null;
  }

  private com.fasterxml.jackson.databind.node.ObjectNode archiveFailure(String relative) throws Exception {
    var detail = BackendSupport.JSON.createObjectNode();
    Path failure = checkpoint.directory.resolve("failure.json");
    if (Files.isRegularFile(failure, LinkOption.NOFOLLOW_LINKS)) {
      JsonNode captured = BackendSupport.JSON.readTree(failure.toFile());
      if (captured instanceof com.fasterxml.jackson.databind.node.ObjectNode object) detail = object;
    }
    Path trace = checkpoint.directory.resolve("trace.zip");
    if (Files.isRegularFile(trace, LinkOption.NOFOLLOW_LINKS)) {
      detail.put("traceArtifactId", archiveFile(trace, "trace.zip", "trace", "application/zip"));
    }
    Path dir = evidenceDirectory(relative);
    String screenshot = detail.path("screenshot").asText();
    detail.remove("screenshot");
    if (dir != null && screenshot.matches("(?i)[^/\\\\:]+\\.png")) {
      Path source = dir.resolve(screenshot);
      if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
        detail.put("screenshotArtifactId", archiveFile(source, "failure.png", "failure-screenshot", "image/png"));
      }
    }
    return detail;
  }

  private int archiveFile(Path source, String file, String type, String mime) throws IOException,SQLException {
    String storedName=scriptId+"-"+file;
    Path stored=api.playwrightReports(id).resolve(storedName);
    Files.copy(source,stored,StandardCopyOption.REPLACE_EXISTING);
    var row = api.db.one("""
        insert into execution_artifacts(run_id,script_id,artifact_type,file_name,stored_path,file_size_bytes,mime_type)
        values(?,?,?,?,?,?,?) returning id
        """,id,scriptId,type,storedName,stored.toString(),Files.size(stored),mime);
    return api.intValue(row.get("id"), 0);
  }

  private void archiveEvidence(String relative) throws Exception {
    Path dir=evidenceDirectory(relative);
    if(dir==null) return;
    for(String file:List.of("report.pdf","report.html","test-cases.json","technical-log.txt")) {
      Path source=dir.resolve(file);
      if(!Files.isRegularFile(source,LinkOption.NOFOLLOW_LINKS)) continue;
      archiveFile(source,file,file.endsWith(".json")?"json":api.artifactType(source),api.mimeType(source));
    }
  }

  private void metadata(Map<String,?> values) throws IOException,SQLException {
    api.db.update("update execution_runs set run_metadata=coalesce(run_metadata,'{}'::jsonb)||?::jsonb where id=?",api.json(values),id);
  }

  private void finish() throws IOException,SQLException {
    var counts=api.db.one("""
        select count(*) filter(where status='passed')::int as passed,count(*) filter(where status='failed')::int as failed,
        count(*) filter(where status='error')::int as errors,count(*) filter(where status='skipped')::int as skipped
        from execution_results where run_id=?
        """,id);
    int passed=api.intValue(counts.get("passed"),0), failed=api.intValue(counts.get("failed"),0),
        errors=api.intValue(counts.get("errors"),0),skipped=api.intValue(counts.get("skipped"),0);
    String status=stopped?"stopped":errors>0?"error":failed>0?"failed":passed==scripts.size()?"passed":"error";
    api.db.update("""
        update execution_runs set status=?::run_status, passed_count=?,failed_count=?,error_count=?,skipped_count=?,
        completed_at=now(), duration_ms=(extract(epoch from (now()-started_at))*1000)::bigint,
        run_metadata=run_metadata||?::jsonb where id=?
        """,status,passed,failed,errors,skipped,api.json(Map.of("finalStatus",status,"pauseSupported",false,"pauseRequested",false,"resultSummary",counts)),id);
    api.logExecution(id,"INFO","Execution "+status+": "+passed+" passed, "+failed+" failed, "+errors+" errors, "+skipped+" skipped.");
    if(!stopped) api.notifyUser(userId,status.equals("passed")?"success":"error",
        status.equals("passed")?"Execution Passed":"Execution Failed",
        name+": "+passed+" passed, "+failed+" failed, "+errors+" errors, "+skipped+" skipped.",
        status.equals("passed")?"pi pi-check":"pi pi-bolt","Test Run","/run/"+id);
    if(!stopped) api.executionExecutor.execute(()->api.sendExecutionCompletionMail(id,name,status,new BackendSupport.ResultSummary(passed,failed,errors,skipped),null));
  }

  void stop() throws SQLException {
    stopped=true; terminate();
    api.logExecution(id,"WARN","Stop requested by operator.");
  }
  /** Ends a run that is still waiting and has no browser process. */
  void cancelQueued() throws IOException,SQLException {
    stopped=true;
    api.db.update("update execution_results set status='skipped',completed_at=now() where run_id=? and status='queued'",id);
    api.logExecution(id,"WARN","Removed from the run queue by operator.");
    finish();
  }
  private void terminate() {
    if(process!=null && process.isAlive()) api.terminateProcessTree(process,1500);
  }
  void pause() throws IOException,SQLException {
    if(checkpoint==null||stopped||process==null||!process.isAlive()) throw new IllegalStateException("Wait for the scenario to start");
    checkpoint.pause(); metadata(Map.of("pauseRequested",true)); api.logExecution(id,"INFO","Pause requested at the next top-level step.");
  }
  void validateEdit(Path path,String proposed) throws IOException {
    if(checkpoint==null||stopped||!path.toRealPath().equals(checkpoint.scenario))
      throw new IllegalStateException("During execution only the paused scenario may be edited.");
    checkpoint.validate(path.toRealPath().toString(),proposed);
  }
  void validateCurrent() throws IOException {
    if(checkpoint==null) throw new IllegalStateException("No live scenario");
    validateEdit(checkpoint.scenario,Files.readString(checkpoint.scenario));
  }
  void resume() throws IOException,SQLException {
    if(checkpoint==null||stopped||process==null||!process.isAlive()) throw new IllegalStateException("No live scenario to resume");
    String corrected = Files.readString(checkpoint.scenario);
    checkpoint.resume(corrected);
    metadata(Map.of("pauseRequested",false));
    api.db.update("update execution_runs set status='running' where id=?",id);
    api.db.update("update execution_results set status='running',yaml_hash=? where run_id=? and script_id=?",fingerprint(corrected),id,scriptId);
    api.logExecution(id,"INFO","Resumed in the same Playwright browser at the pending step.");
  }
}
