package com.noesis;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** A cooperative pause request is acknowledged by the active Node process at a main step boundary. */
final class PlaywrightCheckpoint {
    final boolean supported;
    final Path directory;
    final Path runner;
    final Path scenario;
    final String script;
    private String baseline;
    private String request;

    PlaywrightCheckpoint(Path runner, Path scenario, String script, String source, Path logs, long id, String mode) throws IOException {
        this.runner = runner;
        this.scenario = scenario;
        this.script = script;
        baseline = source;
        String compiled = Files.readString(runner);
        supported = mode.equals("postExecution") && compiled.contains("export class YamlTestRunner")
            && compiled.contains("const currentModulePath =") && compiled.contains("async runStep(")
            && compiled.contains("this.mainSteps = config.steps") && compiled.contains("await this.runStep(");
        directory = Files.createTempDirectory(logs, "control-" + id + "-");
        if (supported) {
            for (String file : List.of("register.mjs","loader.mjs","checkpoints.mjs")) {
                try (InputStream sourceFile = PlaywrightCheckpoint.class.getResourceAsStream("/playwright/" + file)) {
                    if (sourceFile == null) throw new IOException("Missing Studio runner adapter " + file);
                    Files.copy(sourceFile, directory.resolve(file));
                }
            }
        }
    }

    void configure(ProcessBuilder builder) {
        if (!supported) return;
        builder.command().addAll(1, List.of("--import", directory.resolve("register.mjs").toUri().toASCIIString()));
        builder.environment().put("STUDIO_CONTROL_DIR",directory.toString());
        builder.environment().put("STUDIO_RUNNER_PATH",runner.toString());
        builder.environment().put("STUDIO_SCENARIO_PATH",scenario.toString());
    }

    JsonNode state() throws IOException {
        Path file = directory.resolve("checkpoint.json");
        return Files.exists(file) ? BackendSupport.JSON.readTree(file.toFile()) : BackendSupport.JSON.createObjectNode();
    }

    void pause() throws IOException {
        if (!supported) throw new IllegalStateException("Step pausing requires a compatible Noesis post-execution runner");
        if (request != null) throw new IllegalStateException("Pause already requested");
        String token = UUID.randomUUID().toString();
        Path temporary = Files.createTempFile(directory,"pause-",".tmp");
        try {
            Files.writeString(temporary,token);
            Files.move(temporary,directory.resolve("pause"),StandardCopyOption.ATOMIC_MOVE);
            request = token;
        } finally { Files.deleteIfExists(temporary); }
    }

    boolean paused(JsonNode state) {
        return request != null && request.equals(state.path("request").asText()) && state.path("phase").asText().equals("paused");
    }

    String status(JsonNode state) {
        if (request == null) return "running";
        return paused(state) ? "paused" : "pausing";
    }

    void validate(String scriptId, String proposed) throws IOException {
        JsonNode current = state();
        if (!paused(current) || !script.equals(scriptId)) throw new IllegalStateException("Only the paused scenario can be corrected");
        if (baseline.equals(proposed)) return;
        Map<?,?> original = parse(baseline);
        Map<?,?> changed = parse(proposed);
        List<?> previous = (List<?>) original.remove("steps");
        List<?> next = (List<?>) changed.remove("steps");
        int index = current.path("step").asInt() - 1;
        if (index < 0 || previous.size() <= index || next.size() <= index || !(next.get(index) instanceof Map<?,?>))
            throw new IllegalArgumentException("Keep the pending step in the corrected scenario");
        if (!original.equals(changed) || !previous.subList(0,index).equals(next.subList(0,index)))
            throw new IllegalArgumentException("A paused correction can change only the pending step and following steps");
        if (next.stream().skip(index).anyMatch(step -> !(step instanceof Map<?,?>)))
            throw new IllegalArgumentException("Each remaining step must be a YAML mapping");
    }

    void resume(String corrected) throws IOException {
        validate(script, corrected);
        Files.writeString(directory.resolve("resume-" + request + ".yaml"),corrected);
        Files.delete(directory.resolve("pause"));
        request = null;
        baseline = corrected;
    }

    private static Map<?,?> parse(String source) {
        LoaderOptions settings = new LoaderOptions();
        settings.setAllowDuplicateKeys(false);
        try {
            Object document = new Yaml(new SafeConstructor(settings)).load(source);
            if (document instanceof Map<?,?> map && map.get("steps") instanceof List<?>) return new LinkedHashMap<>(map);
        } catch (RuntimeException e) { throw new IllegalArgumentException("Invalid YAML: " + e.getMessage()); }
        throw new IllegalArgumentException("A scenario must contain a steps list");
    }

    void cleanup() {
        try (var files = Files.list(directory)) {
            for (Path file : files.toList()) Files.deleteIfExists(file);
        } catch (IOException e) { System.err.println("Could not remove run control files: "+e.getMessage()); }
        try { Files.deleteIfExists(directory); } catch(IOException ignored) { }
    }
}
