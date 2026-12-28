package com.noesis;

import java.io.IOException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.constructor.SafeConstructor;

final class PlaywrightCatalog {
  static final List<String> ROOTS = List.of("noesis-st-scripts","reusable-yaml-scripts","scenarios","audit-trail-script");
  static boolean yaml(Path file) { return file.getFileName().toString().matches("(?i).*\\.ya?ml"); }

  static Path scenarioPath(Path root, String relative) {
    Path path = root.resolve(relative).normalize();
    if (!yaml(path) || ROOTS.stream().noneMatch(dir -> path.startsWith(root.resolve("yaml-tests").resolve(dir))))
      throw new BackendSupport.ApiException(400, "Not a Playwright scenario path.");
    if (Files.exists(path)) {
      try {
        if (!path.toRealPath().startsWith(root.toRealPath().resolve("yaml-tests")) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
          throw new BackendSupport.ApiException(400, "Invalid scenario file.");
      } catch (IOException e) { throw new BackendSupport.ApiException(404, "Scenario unavailable."); }
    }
    return path;
  }

  static Map<?,?> document(String source) {
    LoaderOptions options = new LoaderOptions();
    options.setAllowDuplicateKeys(false);
    Object parsed;
    try { parsed = new Yaml(new SafeConstructor(options)).load(source); }
    catch (RuntimeException e) { throw new BackendSupport.ApiException(400, "Invalid YAML: " + e.getMessage()); }
    if (!(parsed instanceof Map<?,?> map) || !(map.get("steps") instanceof List<?>))
      throw new BackendSupport.ApiException(400, "A scenario must contain a steps list.");
    return map;
  }

  static List<String> discover(Path root) throws IOException {
    Path base = root.resolve("yaml-tests");
    if (!Files.isDirectory(base) || !Files.isDirectory(root.resolve("dist/src/runtime")) && !Files.isRegularFile(root.resolve("package.json")))
      throw new BackendSupport.ApiException(503,"Playwright checkout unavailable. Check PLAYWRIGHT_AUTOMATION_PATH.");
    var scripts = new ArrayList<String>();
    for (String area : ROOTS) {
      Path directory = base.resolve(area);
      if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) continue;
      try (var files = Files.walk(directory)) {
        for (Path p : files.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) && yaml(f)).sorted().toList()) {
          String relative = root.relativize(p).toString().replace('\\','/');
          scenarioPath(root, relative);
          scripts.add(relative);
        }
      }
    }
    return scripts;
  }

  static String category(String relative) {
    String[] parts=relative.split("/");
    String key = parts[1].equals("noesis-st-scripts") ? parts.length>3 ? parts[2] : "ST Scenarios" :
      parts[1].equals("reusable-yaml-scripts") ? "Reusable Flows" : parts[1];
    return Character.toUpperCase(key.charAt(0)) + key.substring(1).replace('-', ' ');
  }

  static String name(String relative) {
    return Path.of(relative).getFileName().toString().replaceFirst("(?i)\\.ya?ml$","");
  }

  static Map<String,Object> synchronize(BackendSupport.Db db, Path root) throws IOException, SQLException {
    List<String> paths=discover(root);
    var added=new ArrayList<String>(); var updated=new ArrayList<String>(); var removed=new ArrayList<String>();
    try(Connection c=db.connection()) {
      c.setAutoCommit(false);
      try {
        try(Statement s=c.createStatement()) {
          s.execute("select pg_advisory_xact_lock(78923415)");
          s.execute("alter table scripts add column if not exists playwright_present boolean");
        }
        Map<String,Integer> categories=new HashMap<>();
        Map<String,Boolean> existing=new HashMap<>();
        try(Statement s=c.createStatement(); ResultSet r=s.executeQuery("select class_name,playwright_present from scripts where playwright_present is not null")){
          while(r.next()) existing.put(r.getString(1),r.getBoolean(2));
        }
        try(var cat=c.prepareStatement("insert into script_categories(name) values(?) on conflict(name) do update set name=excluded.name returning id");
            var save=c.prepareStatement("""
              insert into scripts(name,class_name,file_path,category_id,is_active,playwright_present) values(?,?,?,?,true,true)
              on conflict(class_name) do update set file_path=excluded.file_path,playwright_present=true,
                is_active=case when scripts.playwright_present is false then true else scripts.is_active end
              where scripts.playwright_present is distinct from true or scripts.file_path<>excluded.file_path
              """)) {
          for(String path:paths){
            String group=category(path);
            if(!categories.containsKey(group)) {
              cat.setString(1,group);
              try(var r=cat.executeQuery()){r.next(); categories.put(group,r.getInt(1));}
            }
            save.setString(1,name(path)); save.setString(2,path); save.setString(3,path); save.setInt(4,categories.get(group));
            save.addBatch();
            if(!existing.containsKey(path) || !existing.get(path)) added.add(path); else updated.add(path);
          }
          save.executeBatch();
        }
        try(var missing=c.prepareStatement("""
            update scripts set is_active=false,playwright_present=false
            where (is_active or playwright_present is true) and not (file_path=any(?::text[])) returning name
            """)){
          missing.setArray(1,c.createArrayOf("text",paths.toArray()));
          try(var r=missing.executeQuery()){while(r.next())removed.add(r.getString(1));}
        }
        c.commit();
      } catch(Exception e){c.rollback();throw e;}
    }
    return Map.of("message","Playwright catalog synchronized","stats",Map.of("added",added.size(),"updated",updated.size(),"removed",removed.size(),"skipped",0),
      "details",Map.of("added",added,"updated",updated,"removed",removed,"skipped",List.of()));
  }
}
