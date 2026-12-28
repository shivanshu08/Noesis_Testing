package com.noesis;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.JsonNode;

final class PlaywrightPreflight {
  static JsonNode check(Path root, List<Map<String,Object>> scripts, String target, Map<String,String> draft)
      throws IOException {
    if (!Files.isRegularFile(root.resolve("dist/src/runtime/data-loader.js"))) {
      throw new BackendSupport.ApiException(409, "Build the Playwright automation checkout before validating scenarios.");
    }
    String module;
    try (var source = PlaywrightPreflight.class.getResourceAsStream("/playwright/preflight.mjs")) {
      if (source == null) throw new IOException("Playwright validation resource is missing.");
      module = new String(source.readAllBytes(), StandardCharsets.UTF_8);
    }
    Path output = Files.createTempFile("noesis-preflight-", ".json");
    Process process = null;
    try {
      var command = new ProcessBuilder("node", "--input-type=module", "--eval", module)
          .directory(root.toFile()).redirectOutput(output.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
      sanitize(command);
      process = command.start();
      try (var input = process.getOutputStream()) {
        BackendSupport.JSON.writeValue(input, Map.of("scripts", scripts, "target", target, "draft", draft));
      }
      if (!process.waitFor(45, TimeUnit.SECONDS)) {
        throw new BackendSupport.ApiException(503, "Playwright validation timed out. Try validating a smaller selection.");
      }
      if (process.exitValue() != 0) {
        throw new BackendSupport.ApiException(503, "Playwright validation could not start. Check the checkout build and Node dependencies.");
      }
      JsonNode issues = BackendSupport.JSON.readTree(output.toFile());
      if (issues == null || !issues.isArray()) throw new IOException("Invalid Playwright validation response.");
      return issues;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Playwright validation interrupted.", e);
    } finally {
      if (process != null && process.isAlive()) process.destroyForcibly();
      Files.deleteIfExists(output);
    }
  }

  static void sanitize(ProcessBuilder builder) {
    builder.environment().keySet().removeIf(key ->
        key.matches("(?i)(DB_.*|PGPASSWORD|JWT_SECRET|SMTP_PASSWORD|STUDIO_.*|MASTER_PASSWORD|NOESIS_MASTER_PASSWORD|NODE_OPTIONS)"));
  }
}
