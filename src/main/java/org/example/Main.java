package org.example;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;

public final class Main {
    private static final String USAGE = "Usage: ./gradlew run --args='<input.jar> <report.json>'";
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().create();

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        if (args.length == 1 && args[0].equals("--help")) {
            out.println(USAGE);
            return 0;
        }
        if (args.length != 2 || args[0].isBlank() || args[1].isBlank()) {
            err.println(USAGE);
            return 2;
        }

        try {
            Path input = Path.of(args[0]);
            Path output = Path.of(args[1]).toAbsolutePath();
            if (!args[0].toLowerCase(Locale.ROOT).endsWith(".jar")) {
                err.println("Input must be a .jar file: " + input);
                return 2;
            }
            if (!Files.isRegularFile(input)) {
                err.println("Cannot read JAR '" + input + "': expected an existing file");
                return 1;
            }
            if (Files.exists(output) && Files.isSameFile(input, output)) {
                err.println("Input JAR and output report must be different files.");
                return 2;
            }

            AnalysisReport report = new JarAnalyzer().analyze(input);
            writeReport(report, output);
            printSummary(report, output, out);
            return 0;
        } catch (InvalidPathException e) {
            err.println("Invalid path: " + e.getMessage());
            return 2;
        } catch (IOException | SecurityException e) {
            err.println(e.getMessage());
            return 1;
        }
    }

    private static void writeReport(AnalysisReport report, Path output) throws IOException {
        try {
            if (Files.isDirectory(output)) {
                throw new IOException("Output path is a directory");
            }
            Files.createDirectories(output.getParent());
            Path temp = Files.createTempFile(output.getParent(), ".bytecode-", ".json");
            try {
                Files.writeString(temp, JSON.toJson(report) + "\n");
                try {
                    Files.move(temp, output, ATOMIC_MOVE, REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, output, REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException e) {
            throw new IOException("Cannot write report '" + output + "': " + e.getMessage(), e);
        }
    }

    private static void printSummary(AnalysisReport report, Path output, PrintStream out) {
        var project = report.project();
        var abc = project.abc();
        out.printf(Locale.ROOT, """
                JAR: %s
                Classes: %d | Interfaces: %d
                Inheritance depth: max %d, average %.4f
                Average overridden methods: %.4f
                Average fields: %.4f
                ABC: A=%d, B=%d, C=%d, value=%.4f
                JSON report: %s
                """, report.jar(), project.classCount(), project.interfaceCount(),
                project.maxInheritanceDepth(), project.averageInheritanceDepth(),
                project.averageOverriddenMethods(), project.averageFields(),
                abc.assignments(), abc.branches(), abc.conditions(), abc.value(), output);
    }
}
