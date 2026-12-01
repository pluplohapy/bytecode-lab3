package org.example;

import org.example.AnalysisReport.Abc;
import org.example.AnalysisReport.ClassMetrics;
import org.example.AnalysisReport.InterfaceMetrics;
import org.example.AnalysisReport.ProjectMetrics;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.JarFile;

import static org.objectweb.asm.Opcodes.*;

final class JarAnalyzer {
    AnalysisReport analyze(Path jarPath) throws IOException {
        Map<String, ClassInfo> types = readJar(jarPath);
        var classes = new ArrayList<ClassMetrics>();
        var interfaces = new ArrayList<InterfaceMetrics>();
        Abc totalAbc = new Abc(0, 0, 0);
        int maxDepth = 0;
        long totalDepth = 0;
        long totalOverrides = 0;
        long totalFields = 0;

        for (ClassInfo type : types.values()) {
            String name = type.name().replace('/', '.');
            totalAbc = totalAbc.plus(type.abc());
            if (type.isInterface()) {
                interfaces.add(new InterfaceMetrics(name, type.abc()));
                continue;
            }

            int depth = inheritanceDepth(type, types);
            int overrides = countOverrides(type, types);
            classes.add(new ClassMetrics(name, depth, overrides, type.fields(), type.abc()));
            maxDepth = Math.max(maxDepth, depth);
            totalDepth += depth;
            totalOverrides += overrides;
            totalFields += type.fields();
        }

        int classCount = classes.size();
        double divisor = Math.max(1, classCount);
        var project = new ProjectMetrics(classCount, interfaces.size(), maxDepth,
                totalDepth / divisor, totalOverrides / divisor, totalFields / divisor, totalAbc);
        return new AnalysisReport(jarPath.getFileName().toString(), project,
                List.copyOf(classes), List.copyOf(interfaces));
    }

    private static Map<String, ClassInfo> readJar(Path path) throws IOException {
        Map<String, ClassInfo> types = new TreeMap<>();
        try (var jar = new JarFile(path.toFile(), false)) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String pathInJar = entry.getName();
                String fileName = pathInJar.substring(pathInJar.lastIndexOf('/') + 1);
                if (!fileName.endsWith(".class") || fileName.equals("module-info.class")
                        || fileName.equals("package-info.class") || pathInJar.startsWith("META-INF/versions/")) {
                    continue;
                }

                ClassInfo type;
                try (var bytes = jar.getInputStream(entry)) {
                    type = readClass(bytes);
                } catch (IOException e) {
                    throw new IOException(pathInJar + ": " + e.getMessage(), e);
                }
                if (types.putIfAbsent(type.name(), type) != null) {
                    throw new IOException("Duplicate class " + type.name() + " at " + pathInJar);
                }
            }
        } catch (IOException e) {
            throw new IOException("Cannot read JAR '" + path + "': " + e.getMessage(), e);
        }
        return types;
    }

    private static ClassInfo readClass(InputStream input) throws IOException {
        byte[] bytes = input.readAllBytes();
        if (bytes.length < 10 || ByteBuffer.wrap(bytes).getInt() != 0xCAFEBABE) { // .class = 0xCAFEBABE
            throw new IOException("Invalid class file header");
        }
        var node = new ClassNode();
        try {
            new ClassReader(bytes).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException e) {
            throw new IOException("Cannot parse class file: " + e, e);
        }

        var methods = new HashMap<MethodSignature, Integer>();
        var bridgeTargets = new HashMap<MethodSignature, MethodSignature>();
        long assignments = 0;
        long branches = 0;
        long conditions = 0;
        for (var method : node.methods) {
            var signature = new MethodSignature(method.name, method.desc);
            if (!method.name.startsWith("<")
                    && (method.access & (ACC_STATIC | ACC_PRIVATE | ACC_SYNTHETIC | ACC_BRIDGE)) == 0) {
                methods.put(signature, method.access);
            }

            for (var instruction : method.instructions) { // подсчет ABC
                switch (instruction.getOpcode()) {
                    case ISTORE, LSTORE, FSTORE, DSTORE, ASTORE -> assignments++;
                    case INVOKEVIRTUAL, INVOKESTATIC, INVOKESPECIAL, INVOKEINTERFACE, INVOKEDYNAMIC -> branches++;
                    case IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE,
                            IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, IF_ICMPLE,
                            IF_ACMPEQ, IF_ACMPNE, IFNULL, IFNONNULL, TABLESWITCH, LOOKUPSWITCH -> conditions++;
                }
                // При стирании типов или ковариантном возврате javac добавляет bridge-метод, который вызывает исходный метод
                if ((method.access & ACC_BRIDGE) != 0 && instruction instanceof MethodInsnNode call
                        && call.owner.equals(node.name) && call.name.equals(method.name)) {
                    bridgeTargets.put(signature, new MethodSignature(call.name, call.desc));
                }
            }
        }

        return new ClassInfo(node.name, node.superName, node.interfaces, (node.access & ACC_INTERFACE) != 0,
                node.fields.size(), methods, bridgeTargets, new Abc(assignments, branches, conditions));
    }

    private static int inheritanceDepth(ClassInfo type, Map<String, ClassInfo> types) throws IOException {
        var seen = new HashSet<String>();
        seen.add(type.name());
        int depth = 0;
        String parentName = type.superName();
        while (parentName != null) {
            ClassInfo parent = types.get(parentName);
            if (parent == null || parent.isInterface()) {
                break;
            }
            if (!seen.add(parentName)) {
                throw new IOException("Cyclic superclass hierarchy for " + type.name());
            }
            depth++;
            parentName = parent.superName();
        }
        return depth;
    }

    private static int countOverrides(ClassInfo type, Map<String, ClassInfo> types) {
        var pending = new ArrayDeque<>(type.interfaces());
        if (type.superName() != null) {
            pending.add(type.superName());
        }
        var seen = new HashSet<String>();
        seen.add(type.name());
        var overridden = new HashSet<MethodSignature>();
        String typePackage = packageName(type.name());

        while (!pending.isEmpty()) {
            String parentName = pending.remove();
            ClassInfo parent = types.get(parentName);
            if (parent == null || !seen.add(parentName)) {
                continue;
            }
            if (parent.superName() != null && !parent.isInterface()) {
                pending.add(parent.superName());
            }
            pending.addAll(parent.interfaces());

            boolean samePackage = typePackage.equals(packageName(parentName));
            for (var method : parent.methods().entrySet()) {
                int parentAccess = method.getValue();
                if ((parentAccess & ACC_FINAL) != 0
                        || (!samePackage && (parentAccess & (ACC_PUBLIC | ACC_PROTECTED)) == 0)) {
                    continue;
                }
                MethodSignature inherited = method.getKey();
                MethodSignature declared = type.bridgeTargets().getOrDefault(inherited, inherited);
                Integer declaredAccess = type.methods().get(declared);
                if (declaredAccess != null && (!parent.isInterface() || (declaredAccess & ACC_PUBLIC) != 0)) {
                    overridden.add(declared);
                }
            }
        }
        return overridden.size();
    }

    private static String packageName(String className) {
        return className.substring(0, className.lastIndexOf('/') + 1);
    }

    private record MethodSignature(String name, String descriptor) {}

    private record ClassInfo(
            String name, String superName, List<String> interfaces, boolean isInterface, int fields,
            Map<MethodSignature, Integer> methods, Map<MethodSignature, MethodSignature> bridgeTargets, Abc abc
    ) {}
}
