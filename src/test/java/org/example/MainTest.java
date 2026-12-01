package org.example;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.example.fixture.PackageParent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainTest {
    @TempDir
    Path directory;

    @Test
    void reportsClassAveragesAndCountsEachOverrideOnce() throws IOException {
        Path jar = jarWith(Root.class, Middle.class, Leaf.class, ParentContract.class,
                ChildContract.class, Data.class, Choice.class);

        JsonObject report = analyze(jar);
        JsonObject project = report.getAsJsonObject("project");

        assertEquals(5, project.get("classCount").getAsInt());
        assertEquals(2, project.get("interfaceCount").getAsInt());
        assertEquals(2, project.get("maxInheritanceDepth").getAsInt());
        assertEquals(3 / 5.0, project.get("averageInheritanceDepth").getAsDouble());
        assertEquals(3 / 5.0, project.get("averageOverriddenMethods").getAsDouble());
        assertEquals(5 / 5.0, project.get("averageFields").getAsDouble());
        assertEquals(3, metricsFor(report, Leaf.class).get("overriddenMethods").getAsInt());
        assertEquals(2, metricsFor(report, Choice.class).get("fields").getAsInt());
    }

    @Test
    void excludesPackagePrivateMethodsDeclaredInAnotherPackage() throws IOException {
        Path jar = jarWith(PackageParent.class, OtherPackage.class);

        JsonObject metrics = metricsFor(analyze(jar), OtherPackage.class);

        assertEquals(0, metrics.get("overriddenMethods").getAsInt());
    }

    @Test
    void treatsTheClassAsRootWhenItsSuperclassIsOutsideTheJar() throws IOException {
        Path jar = jarWith(Middle.class);

        JsonObject metrics = metricsFor(analyze(jar), Middle.class);

        assertEquals(0, metrics.get("inheritanceDepth").getAsInt());
    }

    @Test
    void countsAbcInstructionsIncludingInitializersAndInterfaceCode() throws IOException {
        Path jar = jarWith(Code.class, WithCode.class);

        JsonObject report = analyze(jar);
        JsonObject code = metricsFor(report, Code.class).getAsJsonObject("abc");
        JsonObject total = report.getAsJsonObject("project").getAsJsonObject("abc");

        assertEquals(9, code.get("assignments").getAsInt());
        assertEquals(3, code.get("branches").getAsInt());
        assertEquals(3, code.get("conditions").getAsInt());
        assertEquals(Math.sqrt(99), code.get("value").getAsDouble());
        assertEquals(9, total.get("assignments").getAsInt());
        assertEquals(4, total.get("branches").getAsInt());
        assertEquals(3, total.get("conditions").getAsInt());
        assertEquals(Math.sqrt(106), total.get("value").getAsDouble());
    }

    @Test
    void returnsZeroClassMetricsForAnArchiveWithOnlyInterfaces() throws IOException {
        Path jar = jarWith(WithCode.class);

        JsonObject project = analyze(jar).getAsJsonObject("project");

        assertEquals(0, project.get("classCount").getAsInt());
        assertEquals(0, project.get("maxInheritanceDepth").getAsInt());
        assertEquals(0, project.get("averageInheritanceDepth").getAsDouble());
        assertEquals(0, project.get("averageFields").getAsDouble());
        assertEquals(0, project.get("averageOverriddenMethods").getAsDouble());
        assertEquals(1, project.getAsJsonObject("abc").get("branches").getAsInt());
    }

    @Test
    void reportsAnInvalidArchiveWithoutCreatingAnOutputFile() throws IOException {
        Path jar = Files.writeString(directory.resolve("broken.jar"), "no ZIP header");
        Path report = directory.resolve("report.json");
        var error = new ByteArrayOutputStream();

        int status = Main.run(new String[]{jar.toString(), report.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(error));

        assertEquals(1, status);
        assertTrue(error.toString().contains("broken.jar"), error.toString());
        assertFalse(Files.exists(report));
    }

    @Test
    void reportsTheCorruptClassEntryAndPreservesAnExistingReport() throws IOException {
        Path jar = directory.resolve("broken-class.jar");
        try (var archive = new JarOutputStream(Files.newOutputStream(jar))) {
            archive.putNextEntry(new JarEntry("nested/Broken.class"));
            archive.write(new byte[]{1, 2, 3});
            archive.closeEntry();
        }
        Path report = Files.writeString(directory.resolve("report.json"), "previous report");
        var error = new ByteArrayOutputStream();

        int status = Main.run(new String[]{jar.toString(), report.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(error));

        assertEquals(1, status);
        assertTrue(error.toString().contains("nested/Broken.class"), error.toString());
        assertEquals("previous report", Files.readString(report));
    }

    @Test
    void refusesToOverwriteTheInputThroughAnotherPath() throws IOException {
        Path jar = jarWith(Code.class);
        byte[] original = Files.readAllBytes(jar);
        Path alias = Files.createLink(directory.resolve("report.json"), jar);
        var error = new ByteArrayOutputStream();

        int status = Main.run(new String[]{jar.toString(), alias.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(error));

        assertEquals(2, status);
        assertArrayEquals(original, Files.readAllBytes(jar));
    }

    @Test
    void reportsWhenTheOutputCannotBeWritten() throws IOException {
        Path jar = jarWith(Code.class);
        Path report = Files.createDirectory(directory.resolve("report.json"));
        var error = new ByteArrayOutputStream();

        int status = Main.run(new String[]{jar.toString(), report.toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(error));

        assertEquals(1, status);
        assertTrue(error.toString().contains("report.json"), error.toString());
        assertTrue(Files.isDirectory(report));
    }

    @Test
    void rejectsTheFilesystemRootAsAnOutputFile() throws IOException {
        Path jar = jarWith(Code.class);
        var error = new ByteArrayOutputStream();

        int status = Main.run(new String[]{jar.toString(), directory.getRoot().toString()},
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(error));

        assertEquals(1, status);
        assertTrue(error.toString().contains("Cannot write report"), error.toString());
    }

    private JsonObject analyze(Path jar) throws IOException {
        Path report = directory.resolve("reports/metrics.json");
        var output = new ByteArrayOutputStream();
        var error = new ByteArrayOutputStream();
        int status = Main.run(new String[]{jar.toString(), report.toString()},
                new PrintStream(output), new PrintStream(error));
        assertEquals(0, status, error::toString);
        assertTrue(output.toString().contains("ABC"));
        return JsonParser.parseString(Files.readString(report)).getAsJsonObject();
    }

    private static JsonObject metricsFor(JsonObject report, Class<?> type) {
        for (var entry : report.getAsJsonArray("classes")) {
            JsonObject metrics = entry.getAsJsonObject();
            if (metrics.get("name").getAsString().equals(type.getName())) {
                return metrics;
            }
        }
        throw new AssertionError("Missing class in report: " + type.getName());
    }

    private Path jarWith(Class<?>... types) throws IOException {
        Path jar = directory.resolve("test classes.jar");
        try (var archive = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Class<?> type : types) {
                String classFile = type.getName().replace('.', '/') + ".class";
                archive.putNextEntry(new JarEntry("module/target/classes/" + classFile));
                try (var bytes = type.getResourceAsStream("/" + classFile)) {
                    bytes.transferTo(archive);
                }
                archive.closeEntry();
            }
            archive.putNextEntry(new JarEntry("nested/package-info.class"));
            archive.write(new byte[]{1, 2, 3});
            archive.closeEntry();
            archive.putNextEntry(new JarEntry("module-info.class"));
            archive.write(new byte[]{1, 2, 3});
            archive.closeEntry();
        }
        return jar;
    }

    interface ParentContract<T> {
        void same();
        T echo(T value);
    }

    interface ChildContract extends ParentContract<String> {}

    static class Root {
        static int staticField;
        int instanceField;

        public void same() {}
        protected Number number() { return 1; }
        private void hidden() {}
        static void helper() {}
    }

    abstract static class Middle extends Root implements ChildContract {}

    static final class Leaf extends Middle {
        @Override public void same() {}
        @Override public String echo(String value) { return value; }
        @Override protected Integer number() { return 1; }
        public Integer echo(Integer value) { return value; }
        public void same(int value) {}
        public void hidden() {}
        static void helper() {}
    }

    static class OtherPackage extends PackageParent {
        public void packageMethod() {}
    }

    record Data(int value) {}

    enum Choice { ONLY }

    static class Code {
        static int field = Math.abs(-1);

        static String instructions(Object object, int value) {
            int local = value;
            local++;
            if (object == null) {
                local = -local;
            }
            switch (local) {
                case 0: local = 1; break;
                case 1: local = 2; break;
                case 2: local = 3; break;
                default: local = 4;
            }
            switch (value) {
                case 1: local = 5; break;
                case 100: local = 6; break;
                default: local = 7;
            }
            return "#" + local;
        }
    }

    interface WithCode {
        default int size() {
            return Math.abs(-10);
        }
    }
}
