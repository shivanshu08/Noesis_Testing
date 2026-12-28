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
    private final String target;
    /** What the running browser has loaded: the scenario source and its JSON files. */
    private String baseline;
    private final Map<Path,String> loadedData = new LinkedHashMap<>();
    private String request;

    PlaywrightCheckpoint(Path runner, Path scenario, String source, Set<Path> dataFiles, Path logs, long id, String mode, String target) throws IOException {
        this.runner = runner;
        this.scenario = scenario;
        this.target = target;
        baseline = source;
        for (Path file : dataFiles) loadedData.put(file, Files.readString(file));
        String compiled = Files.readString(runner);
        supported = mode.equals("postExecution") && compiled.contains("export class YamlTestRunner")
            && compiled.contains("const currentModulePath =") && compiled.contains("async runStep(")
            && compiled.contains("this.mainSteps = config.steps") && compiled.contains("await this.runStep(");
        directory = Files.createTempDirectory(logs, "control-" + id + "-");
        if (supported) {
            for (String file : List.of("register.mjs","loader.mjs","checkpoints.mjs","live-data.mjs")) {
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
        builder.environment().put("STUDIO_TARGET",target);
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

    void validate(String proposed) throws IOException {
        JsonNode current = state();
        if (!paused(current)) throw new IllegalStateException("Only the paused scenario can be corrected");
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

    /**
     * Hands the saved corrections to the paused process and waits for its answer. The process stays paused when it cannot
     * apply them. Returns the names of the JSON values that were replaced in the running browser.
     */
    List<String> resume(String corrected, boolean keepLoadedData) throws IOException {
        validate(corrected);
        var changed = new ArrayList<Map<String,String>>();
        var current = new LinkedHashMap<Path,String>();
        for (var entry : loadedData.entrySet()) {
            String content = Files.readString(entry.getKey());
            current.put(entry.getKey(), content);
            if (!content.equals(entry.getValue()))
                changed.add(Map.of("path", entry.getKey().toString(), "before", entry.getValue(), "after", content));
        }
        String attempt = UUID.randomUUID().toString();
        Path temporary = Files.createTempFile(directory, "resume-", ".tmp");
        try {
            BackendSupport.JSON.writeValue(temporary.toFile(),
                Map.of("attempt", attempt, "yaml", corrected, "data", keepLoadedData ? List.of() : changed));
            Files.move(temporary, directory.resolve("resume.json"), StandardCopyOption.ATOMIC_MOVE);
        } finally { Files.deleteIfExists(temporary); }
        JsonNode answer = answer(attempt);
        if (attempt.equals(answer.path("rejected").asText()))
            throw new BackendSupport.ApiException(409, answer.path("message").asText(), answer.path("reason").asText());
        request = null;
        baseline = corrected;
        loadedData.putAll(current);
        var updated = new ArrayList<String>();
        answer.path("updated").forEach(name -> updated.add(name.asText()));
        return updated;
    }

    private JsonNode answer(String attempt) throws IOException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < deadline) {
            JsonNode state = state();
            if (attempt.equals(state.path("resumed").asText()) || attempt.equals(state.path("rejected").asText())) return state;
            try { Thread.sleep(50); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        Files.deleteIfExists(directory.resolve("resume.json"));
        throw new IllegalStateException("The paused browser did not answer. Try again, or stop this script");
    }

    /** Withdraws a pause that was requested. A process that has just reached it continues unchanged. */
    void cancelPause() throws IOException {
        Files.deleteIfExists(directory.resolve("pause"));
        request = null;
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
