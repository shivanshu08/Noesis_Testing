package com.noesis;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * Runs the scripts of one Manager execution, each in its own browser process. Up to "parallel" scripts run at once, and a
 * script waits for its prerequisites. All state is guarded by api.playwrightControls, which is also notified on each change.
 */
final class PlaywrightRun {
  private final ExecutionSupportFeature api;
  private final Object lock;
  final int id;
  private final String name;
  private final int userId;
  private final Path root;
  private final Map<String,Object> options;
  private final int parallel;
  private final List<Map<String,Object>> scripts;
  private final Map<Integer,List<Integer>> dependencies;
  private final List<Map<String,Object>> pending;
  /** Scripts that are running or paused, by script id. */
  private final Map<Integer,Lane> lanes = new LinkedHashMap<>();
  /** Scripts that ended, and whether they passed. */
  private final Map<Integer,Boolean> finished = new HashMap<>();
  private boolean stopped;
  private boolean scriptStopped;
  /** Set while the whole run is paused, so that no further script starts. */
  private boolean holding;

  PlaywrightRun(ExecutionSupportFeature api,int id,String name,int userId,Path root,Map<String,Object> options,List<Map<String,Object>> scripts,
      Map<Integer,List<Integer>> dependencies) {
    this.api=api; this.lock=api.playwrightControls; this.id=id; this.name=name; this.userId=userId; this.root=root; this.options=options;
    this.scripts=scripts; this.dependencies=dependencies; this.parallel=Math.max(1,api.intValue(options.get("parallel"),1));
    this.pending=new ArrayList<>(scripts);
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
    try {
      synchronized(lock) {
        startReadyScripts();
        publish();
        while(!lanes.isEmpty() || !stopped && !pending.isEmpty()) {
          lock.wait();
          if(!stopped) startReadyScripts();
          publish();
        }
      }
    } catch(Exception e) {
      synchronized(lock) {
        String reason=Objects.toString(e.getMessage(),e.getClass().getSimpleName());
        lanes.values().forEach(Lane::terminate);
        try {
          api.logExecution(id,"ERROR","Execution error: "+reason);
          api.db.update("update execution_results set status='error',error_message=?,completed_at=now() where run_id=? and status in ('running','paused')",reason,id);
        } catch(SQLException dbError){dbError.printStackTrace();}
      }
    } finally {
      synchronized(lock) {
        try {
          api.db.update("update execution_results set status='skipped',completed_at=now() where run_id=? and status in ('running','paused','queued')",id);
          finish();
        } catch(Exception e){e.printStackTrace();}
        finally {
          api.playwrightControls.remove(id);
          api.startNextQueuedRun();
        }
      }
    }
  }

  /** Starts every script whose prerequisites passed while a browser is free, and skips those whose prerequisites did not. */
  private void startReadyScripts() throws SQLException {
    for(var waiting=pending.iterator();waiting.hasNext();) {
      var script=waiting.next();
      int scriptId=scriptId(script);
      var prerequisites=dependencies.getOrDefault(scriptId,List.of());
      var blocker=prerequisites.stream().filter(prerequisite->Boolean.FALSE.equals(finished.get(prerequisite))).findFirst();
      if(blocker.isPresent()) {
        String reason="Blocked by prerequisite scenario #"+blocker.get()+".";
        api.db.update("""
            update execution_results set status='skipped',completed_at=now(),blocked_by_script_id=?,error_message=?
            where run_id=? and script_id=?
            """,blocker.get(),reason,id,scriptId);
        api.logExecution(id,scriptId,"WARN",script.get("name")+": "+reason);
        waiting.remove();
        finished.put(scriptId,false);
        continue;
      }
      if(holding || lanes.size()>=parallel || prerequisites.stream().anyMatch(this::unfinished)) continue;
      waiting.remove();
      int number=1;
      while(browserInUse(number)) number++;
      var lane=new Lane(script,number);
      lanes.put(scriptId,lane);
      api.executionExecutor.execute(lane::run);
    }
  }

  private boolean browserInUse(int number) {
    return lanes.values().stream().anyMatch(lane->lane.number==number);
  }

  private boolean unfinished(int scriptId) {
    return !finished.containsKey(scriptId) && scripts.stream().anyMatch(script->scriptId(script)==scriptId);
  }

  private static int scriptId(Map<String,Object> script) { return ((Number)script.get("id")).intValue(); }

  /** Saves what the screens show while the run is live. The single-script fields describe the script that needs attention first. */
  private void publish() throws IOException,SQLException {
    var values=new LinkedHashMap<String,Object>();
    values.put("lanes",lanes.values().stream().map(Lane::view).toList());
    values.put("holding",holding);
    var current=lanes.values().stream().filter(lane->lane.paused).findFirst().or(()->lanes.values().stream().findFirst());
    current.ifPresent(lane->{
      values.put("activeScriptId",lane.scriptId);
      values.put("activeScriptName",lane.script.get("name"));
      values.put("checkpoint",lane.progress);
    });
    values.put("pauseSupported",!pending.isEmpty() || lanes.values().stream().anyMatch(Lane::canPause));
    boolean paused=lanes.isEmpty() ? holding : lanes.values().stream().allMatch(lane->lane.paused);
    values.put("pauseRequested",!paused && (holding || lanes.values().stream().anyMatch(lane->lane.pauseRequested)));
    api.db.update("""
        update execution_runs er set status=?::run_status,run_metadata=coalesce(run_metadata,'{}'::jsonb)||?::jsonb,
        passed_count=c.passed,failed_count=c.failed,error_count=c.errors,skipped_count=c.skipped
        from (select count(*) filter(where status='passed') as passed,count(*) filter(where status='failed') as failed,
          count(*) filter(where status='error') as errors,count(*) filter(where status='skipped') as skipped
          from execution_results where run_id=?) c
        where er.id=? and er.status in ('running','paused')
        """,paused?"paused":"running",api.json(values),id,id);
  }

  /** One script in its own browser process. */
  private final class Lane {
    final Map<String,Object> script;
    final int scriptId;
    final int number;
    PlaywrightCheckpoint checkpoint;
    ScenarioFiles files;
    private Process process;
    private boolean cancelled;
    private boolean pauseRequested;
    private boolean paused;
    private JsonNode progress = BackendSupport.JSON.createObjectNode();
    private String startedAt;

    Lane(Map<String,Object> script,int number) {
      this.script=script; this.scriptId=scriptId(script); this.number=number;
    }

    Map<String,Object> view() {
      var view=new LinkedHashMap<String,Object>();
      view.put("scriptId",scriptId);
      view.put("name",script.get("name"));
      view.put("browser",number);
      view.put("startedAt",startedAt);
      view.put("status",cancelled?"stopping":paused?"paused":pauseRequested?"pausing":"running");
      view.put("pauseSupported",checkpoint!=null && checkpoint.supported);
      view.put("checkpoint",progress);
      return view;
    }

    boolean canPause() { return checkpoint!=null && checkpoint.supported; }

    void log(String severity,String message) throws SQLException { api.logExecution(id,scriptId,severity,message); }

    void run() {
      boolean passed=false;
      try { passed=executeScript(); }
      catch(Exception e) {
        synchronized(lock) {
          terminate();
          if(!stopped && !cancelled) try {
            String reason=Objects.toString(e.getMessage(),e.getClass().getSimpleName());
            log("ERROR","Execution error: "+reason);
            api.db.update("update execution_results set status='error',error_message=?,completed_at=now() where run_id=? and script_id=?",reason,id,scriptId);
          } catch(SQLException dbError){dbError.printStackTrace();}
        }
      } finally {
        synchronized(lock) {
          try {
            terminate();
            if(checkpoint!=null) checkpoint.cleanup();
            if(process!=null) api.browserProcesses.remove(process);
            if(cancelled && !stopped) {
              api.db.update("update execution_results set status='skipped',error_message='Stopped by operator.',completed_at=now() where run_id=? and script_id=?",id,scriptId);
            }
          } catch(SQLException e){e.printStackTrace();}
          finally {
            lanes.remove(scriptId);
            finished.put(scriptId,passed);
            lock.notifyAll();
          }
        }
      }
    }

    private boolean executeScript() throws Exception {
      final Process child;
      synchronized(lock) {
        if(stopped || cancelled) return false;
        Path path=file(root,script);
        Path runner=root.resolve("dist/src/runtime/yaml-test-runner.js");
        Path archive=api.playwrightReports(id);
        Files.createDirectories(archive);
        String yaml = Files.readString(path);
        files=ScenarioFiles.scan(path);
        checkpoint=new PlaywrightCheckpoint(runner,path,yaml,files.data(),archive,id,(String)options.get("mode"),(String)options.get("target"));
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
        startedAt=java.time.Instant.now().toString();
        metadata(Map.of("command",String.join(" ",command)));
        api.db.update("update execution_results set status='running',started_at=now(),yaml_hash=? where run_id=? and script_id=?",
            fingerprint(yaml),id,scriptId);
        log("INFO","Starting Playwright scenario "+script.get("filePath")+(parallel>1?" in browser "+number:""));
        process=builder.start(); child=process;
        api.browserProcesses.add(child);
        if(holding && checkpoint.supported) pause();
        publish();
      }
      StringBuilder tail=new StringBuilder();
      String[] evidence={null};
      CompletableFuture<Void> output=CompletableFuture.runAsync(()->{
        try(var reader=new BufferedReader(new InputStreamReader(child.getInputStream(),StandardCharsets.UTF_8))) {
          String line;
          while((line=reader.readLine())!=null) {
            log(api.severity(line),line);
            if(evidence[0]==null && line.startsWith("Evidence: ")) evidence[0]=line.substring(10).strip().replace('\\','/');
            tail.append(line).append('\n');
            if(tail.length()>128*1024) tail.delete(0,tail.length()-96*1024);
          }
        } catch(Exception e) {throw new CompletionException(e);}
      },api.executionExecutor);
      long budget=TimeUnit.MINUTES.toNanos(Math.max(1,api.env.intValue("EXECUTION_TIMEOUT_MINUTES",90)));
      long tick=System.nanoTime();
      while(!child.waitFor(250,TimeUnit.MILLISECONDS)) {
        synchronized(lock) {
          if(stopped || cancelled) {terminate(); break;}
          if(output.isCompletedExceptionally()) output.join();
          publishProgress();
          long now=System.nanoTime();
          if(!paused) budget-=now-tick;
          tick=now;
          if(budget<=0) {terminate();throw new IOException("Playwright scenario timed out");}
        }
      }
      output.get(30,TimeUnit.SECONDS);
      synchronized(lock) {
        if(stopped || cancelled) return false;
        publishProgress();
        int exit=child.exitValue();
        String status=exit==0?"passed":"failed";
        var detail = BackendSupport.JSON.createObjectNode();
        if (exit != 0) {
          try { detail = archiveFailure(evidence[0]); }
          catch(Exception failure){log("WARN","Could not archive Playwright failure evidence.");}
        }
        String fallback = ExecutionFeature.extractFailureLine(tail.toString().replaceAll("\\x1B\\[[;\\d]*m", ""));
        String error = detail.path("message").asText();
        if (error.isBlank()) error = fallback.isBlank() ? "Playwright exited with code " + exit : fallback;
        api.db.update("""
            update execution_results set status=?::result_status,completed_at=now(),
            duration_ms=(extract(epoch from (now()-started_at))*1000)::bigint,log_output=?,error_message=?,failure_details=?::jsonb
            where run_id=? and script_id=?
            """,status,tail.toString(),exit==0?null:api.trim(error, 3000),detail.isEmpty()?null:detail.toString(),id,scriptId);
        log(exit==0?"INFO":"ERROR","Scenario "+script.get("name")+" "+status+" (exit "+exit+")");
        try {archiveEvidence(evidence[0]);}
        catch(Exception e){log("WARN","Report archive failed: "+e.getMessage());}
        return exit==0;
      }
    }

    private void publishProgress() throws IOException,SQLException {
      JsonNode state=checkpoint.state();
      boolean nowPaused=checkpoint.paused(state);
      var visible=BackendSupport.JSON.createObjectNode();
      for(String field:List.of("phase","step","total","name")) if(state.has(field)) visible.set(field,state.get(field));
      boolean nowRequested="pausing".equals(checkpoint.status(state));
      if(visible.equals(progress) && nowPaused==paused && nowRequested==pauseRequested) return;
      boolean justPaused=nowPaused && !paused;
      progress=visible; paused=nowPaused; pauseRequested=nowRequested;
      if(justPaused) {
        api.db.update("update execution_results set status='paused' where run_id=? and script_id=?",id,scriptId);
        log("INFO","Paused before step "+state.path("step").asInt()+": "+state.path("name").asText());
      }
      publish();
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
      return api.storeArtifact(id,scriptId,type,storedName,stored,mime);
    }

    private void archiveEvidence(String relative) throws Exception {
      Path dir=evidenceDirectory(relative);
      if(dir==null) return;
      log("INFO","Report folder: "+dir);
      // The runner chooses the report name, for example "System Test Script.pdf".
      List<Path> reports;
      try(var files=Files.list(dir)) {
        reports=files.filter(file->Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))
            .filter(file->file.getFileName().toString().matches("(?i).+\\.(pdf|html)|test-cases\\.json|technical-log\\.txt")).sorted().toList();
      }
      for(Path source:reports) {
        String file=source.getFileName().toString();
        archiveFile(source,file,file.endsWith(".json")?"json":api.artifactType(source),api.mimeType(source));
      }
    }

    void pause() throws IOException,SQLException {
      if(checkpoint==null || cancelled || process==null || !process.isAlive()) throw new IllegalStateException("Wait for the scenario to start");
      checkpoint.pause();
      pauseRequested=true;
      log("INFO","Pause requested at the next top-level step.");
    }

    /** Continues in the same browser with the YAML and JSON that are saved now. */
    void resume(boolean keepLoadedData) throws IOException,SQLException {
      if(checkpoint==null || cancelled || process==null || !process.isAlive()) throw new IllegalStateException("No live scenario to resume");
      String corrected=Files.readString(checkpoint.scenario);
      var updated=checkpoint.resume(corrected,keepLoadedData);
      paused=false; pauseRequested=false;
      api.db.update("update execution_results set status='running',yaml_hash=? where run_id=? and script_id=?",fingerprint(corrected),id,scriptId);
      log("INFO","Resumed in the same Playwright browser at the pending step.");
      if(!updated.isEmpty()) log("INFO","Updated in the running browser from JSON: "+String.join(", ",updated)+".");
    }

    void cancelPause() throws IOException,SQLException {
      checkpoint.cancelPause();
      pauseRequested=false;
      log("INFO","Pause cancelled.");
    }

    void stop() throws SQLException {
      cancelled=true;
      terminate();
      log("WARN","Stop requested by operator for this script.");
    }

    private void terminate() {
      if(process!=null && process.isAlive()) api.terminateProcessTree(process,1500);
    }

    void validateEdit(Path path,String proposed) throws IOException {
      if(path.equals(checkpoint==null?null:checkpoint.scenario)) {
        if(!paused) throw new IllegalStateException(script.get("name")+" is running. Pause it before you edit it.");
        checkpoint.validate(proposed);
      } else if(files!=null && files.data().contains(path)) {
        if(!paused) throw new BackendSupport.ApiException(409,script.get("name")+" is running with this data. Pause it before you edit the file.","in-use");
      } else if(files!=null && (files.shared().contains(path) || files.dynamic() && PlaywrightCatalog.yaml(path))) {
        throw new IllegalStateException(script.get("name")+" is using this file. Wait for it to finish before you edit it.");
      }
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
    String status=stopped||scriptStopped&&errors+failed==0?"stopped":errors>0?"error":failed>0?"failed":passed==scripts.size()?"passed":"error";
    api.db.update("""
        update execution_runs set status=?::run_status, passed_count=?,failed_count=?,error_count=?,skipped_count=?,
        completed_at=now(), duration_ms=(extract(epoch from (now()-started_at))*1000)::bigint,
        run_metadata=run_metadata||?::jsonb where id=?
        """,status,passed,failed,errors,skipped,api.json(Map.of("lanes",List.of(),"holding",false,"finalStatus",status,"pauseSupported",false,"pauseRequested",false,"resultSummary",counts)),id);
    api.logExecution(id,"INFO","Execution "+status+": "+passed+" passed, "+failed+" failed, "+errors+" errors, "+skipped+" skipped.");
    if(!stopped) api.notifyUser(userId,status.equals("passed")?"success":"error",
        status.equals("passed")?"Execution Passed":"Execution Failed",
        name+": "+passed+" passed, "+failed+" failed, "+errors+" errors, "+skipped+" skipped.",
        status.equals("passed")?"pi pi-check":"pi pi-bolt","Test Run","/run/"+id);
    if(!stopped) api.executionExecutor.execute(()->api.sendExecutionCompletionMail(id,name,status,new BackendSupport.ResultSummary(passed,failed,errors,skipped),null));
  }

  /** The lane of one script, or null when the request is for the whole run. */
  private Lane lane(int scriptId) {
    if(scriptId<=0) return null;
    var lane=lanes.get(scriptId);
    if(lane==null) throw new IllegalStateException("This script is not running now");
    return lane;
  }

  void stop(int scriptId) throws IOException,SQLException {
    var lane=lane(scriptId);
    if(lane!=null) {
      scriptStopped=true;
      lane.stop();
      publish();
      return;
    }
    stopped=true;
    lanes.values().forEach(Lane::terminate);
    api.logExecution(id,"WARN","Stop requested by operator.");
    lock.notifyAll();
  }

  /** Ends a run that is still waiting and has no browser process. */
  void cancelQueued() throws IOException,SQLException {
    stopped=true;
    api.db.update("update execution_results set status='skipped',completed_at=now() where run_id=? and status='queued'",id);
    api.logExecution(id,"WARN","Removed from the run queue by operator.");
    finish();
  }
  void pause(int scriptId) throws IOException,SQLException {
    var lane=lane(scriptId);
    if(lane!=null) lane.pause();
    else {
      var pausable=lanes.values().stream().filter(active->active.canPause() && !active.pauseRequested && !active.paused).toList();
      boolean starting=lanes.values().stream().anyMatch(active->active.checkpoint==null);
      if(pausable.isEmpty() && pending.isEmpty() && !starting) throw new IllegalStateException(lanes.values().stream().anyMatch(Lane::canPause)
          ? "Pause already requested" : "Step pausing requires a compatible Noesis post-execution runner");
      holding=true;
      for(var active:pausable) active.pause();
      if(!pending.isEmpty()) api.logExecution(id,"INFO","No further script starts until the run is resumed.");
    }
    publish();
    lock.notifyAll();
  }

  void resume(int scriptId,boolean keepLoadedData) throws IOException,SQLException {
    var lane=lane(scriptId);
    if(lane!=null) lane.resume(keepLoadedData);
    else {
      if(!holding && lanes.values().stream().noneMatch(active->active.paused || active.pauseRequested))
        throw new IllegalStateException("This run is not paused");
      BackendSupport.ApiException rejected=null;
      for(var active:lanes.values()) {
        try {
          if(active.paused) active.resume(keepLoadedData);
          else if(active.pauseRequested) active.cancelPause();
        } catch(BackendSupport.ApiException e) {rejected=e;}
        catch(IllegalStateException|IllegalArgumentException e) {rejected=new BackendSupport.ApiException(409,active.script.get("name")+": "+e.getMessage());}
      }
      if(rejected!=null) { publish(); throw rejected; }
      holding=false;
    }
    publish();
    lock.notifyAll();
  }

  /** Refuses a change to a file that a running browser may still read. */
  void validateEdit(Path path,String proposed) throws IOException {
    Path file=path.toRealPath();
    for(var lane:lanes.values()) lane.validateEdit(file,proposed);
  }

  void validateCurrent() throws IOException {
    var waiting=lanes.values().stream().filter(lane->lane.paused).toList();
    if(waiting.isEmpty()) throw new IllegalStateException("No paused scenario");
    for(var lane:waiting) lane.checkpoint.validate(Files.readString(lane.checkpoint.scenario));
  }
}
