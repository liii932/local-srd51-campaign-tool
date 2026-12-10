package com.dndtool.service.storage;

import java.io.File;
import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Starts the application in a fresh JVM with explicit bundled rules resource selection. */
public final class BundledRuleTestProcess {
    private BundledRuleTestProcess() { }

    public static void run(Path temporary, String zipName, byte[] replacement, Class<?> worker,
                           String... arguments) throws Exception {
        runWithResource(temporary, "storage/rules/" + zipName + ".zip", replacement, worker, arguments);
    }

    static void runWithResource(Path temporary, String resource, byte[] replacement, Class<?> worker,
                                String... arguments) throws Exception {
        Path override = temporary.resolve("replacement-resource");
        if (replacement != null) Files.write(override, replacement);
        var command = new ArrayList<>(List.of(BundledRuleTestProcess.class.getName(), resource,
                replacement == null ? "" : override.toString(), worker.getName()));
        command.addAll(List.of(arguments));
        runWorker(temporary, classpath(), command, 60);
    }

    public static void runPackagedRules(Path temporary, Class<?> worker, String... arguments) throws Exception {
        // Surefire places fixed test rule ZIPs and their manifest ahead of the application output.
        String packagedClasspath = Arrays.stream(classpath().split(Pattern.quote(File.pathSeparator)))
                .filter(entry -> !Path.of(entry).endsWith(Path.of("src", "test", "fixtures", "application-rules"))
                        && !Path.of(entry).endsWith(Path.of("target", "fixture-rule-manifest")))
                .collect(Collectors.joining(File.pathSeparator));
        var command = new ArrayList<>(List.of(worker.getName()));
        command.addAll(List.of(arguments));
        runWorker(temporary, packagedClasspath, command, 180);
    }

    private static String classpath() {
        return System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
    }

    private static void runWorker(Path temporary, String classpath, List<String> entry, long timeoutSeconds) throws Exception {
        Path output = temporary.resolve("bundled-rule-child.txt");
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir")));
        String sqliteTemporary = System.getProperty("org.sqlite.tmpdir");
        if (sqliteTemporary != null) command.add("-Dorg.sqlite.tmpdir=" + sqliteTemporary);
        command.addAll(List.of("-cp", classpath));
        command.addAll(entry);
        var process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(timeoutSeconds, TimeUnit.SECONDS), "Bundled-rule test worker did not complete");
            assertEquals(0, process.exitValue(), Files.readString(output));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        String resource = args[0];
        URL replacement = args[1].isEmpty() ? null : Path.of(args[1]).toUri().toURL();
        URL[] classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(BundledRuleTestProcess::classpathUrl).toArray(URL[]::new);
        try (var isolated = new URLClassLoader(classpath, ClassLoader.getPlatformClassLoader()) {
            @Override public URL findResource(String name) {
                return resource.equals(name) ? replacement : super.findResource(name);
            }

            @Override public Enumeration<URL> findResources(String name) throws IOException {
                if (!resource.equals(name)) return super.findResources(name);
                return replacement == null ? Collections.emptyEnumeration()
                        : Collections.enumeration(List.of(replacement));
            }
        }) {
            // Dependencies, application code and the worker must all use this same filtered classpath.
            Thread.currentThread().setContextClassLoader(isolated);
            Class<?> worker = Class.forName(args[2], true, isolated);
            String[] arguments = Arrays.copyOfRange(args, 3, args.length);
            worker.getMethod("main", String[].class).invoke(null, (Object) arguments);
        }
    }

    private static URL classpathUrl(String entry) {
        try { return Path.of(entry).toUri().toURL(); }
        catch (MalformedURLException invalid) { throw new IllegalArgumentException("Invalid test classpath entry", invalid); }
    }
}
