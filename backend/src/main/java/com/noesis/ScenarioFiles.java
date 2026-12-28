package com.noesis;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * The files a scenario reads. "data" holds the JSON files the scenario lists itself, "shared" everything that its reusable
 * flows read, and "dynamic" is set when a flow is chosen at run time and cannot be known in advance.
 */
record ScenarioFiles(Set<Path> data, Set<Path> shared, boolean dynamic) {

  static ScenarioFiles scan(Path scenario) {
    var data = new LinkedHashSet<Path>();
    var shared = new LinkedHashSet<Path>();
    boolean dynamic = false;
    var remaining = new ArrayDeque<>(List.of(scenario));
    var seen = new HashSet<Path>();
    while (!remaining.isEmpty()) {
      Path file = remaining.poll();
      if (!seen.add(file)) continue;
      if (!file.equals(scenario)) shared.add(file);
      Map<?,?> document;
      try { document = PlaywrightCatalog.document(Files.readString(file)); }
      catch (IOException | BackendSupport.ApiException unreadable) { continue; }
      if (document.get("dataFiles") instanceof List<?> references)
        for (Object reference : references) add(file, reference, file.equals(scenario) ? data : shared);
      var flows = new ArrayList<>();
      collectFlows(document, flows);
      for (Object flow : flows) {
        if (String.valueOf(flow).contains("${")) dynamic = true;
        else add(file, flow, remaining);
      }
    }
    return new ScenarioFiles(data, shared, dynamic);
  }

  private static void add(Path from, Object reference, Collection<Path> files) {
    if (!(reference instanceof String text) || text.isBlank()) return;
    try { files.add(from.resolveSibling(text.replace('\\', '/')).toRealPath()); }
    catch (IOException | InvalidPathException missing) { /* Validation reports missing files. */ }
  }

  private static void collectFlows(Object value, List<Object> flows) {
    if (value instanceof List<?> items) items.forEach(item -> collectFlows(item, flows));
    else if (value instanceof Map<?,?> map) map.forEach((key, entry) -> {
      if ("runScript".equals(key)) flows.add(entry instanceof Map<?,?> flow ? flow.get("path") : entry);
      collectFlows(entry, flows);
    });
  }
}
