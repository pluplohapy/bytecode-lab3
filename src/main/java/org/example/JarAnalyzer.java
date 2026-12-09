package org.example;

import org.example.AnalysisReport.Abc;
import org.example.AnalysisReport.ClassMetrics;
import org.example.AnalysisReport.InterfaceMetrics;
import org.example.AnalysisReport.ProjectMetrics;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;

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
        var visitor = new ClassMetricsVisitor();
        try {
            new ClassReader(bytes).accept(visitor, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (RuntimeException e) {
            throw new IOException("Cannot parse class file: " + e, e);
        }
        return visitor.toClassInfo();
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

    private static final class ClassMetricsVisitor extends ClassVisitor {
        private final Map<MethodSignature, Integer> methods = new HashMap<>();
        private final Map<MethodSignature, MethodSignature> bridgeTargets = new HashMap<>();
        private String className;
        private String superName;
        private List<String> interfaces;
        private boolean isInterface;
        private int fields;
        private long assignments;
        private long branches;
        private long conditions;

        private ClassMetricsVisitor() {
            super(ASM9);
        }

        @Override
        public void visit(int version, int access, String name, String signature, String superName,
                          String[] interfaces) {
            className = name;
            this.superName = superName;
            this.interfaces = List.of(interfaces);
            isInterface = (access & ACC_INTERFACE) != 0;
        }

        @Override
        public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
            fields++;
            return null;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                         String[] exceptions) {
            var methodSignature = new MethodSignature(name, descriptor);
            if (!name.startsWith("<") && (access & (ACC_STATIC | ACC_PRIVATE | ACC_SYNTHETIC | ACC_BRIDGE)) == 0) {
                methods.put(methodSignature, access);
            }

            boolean bridge = (access & ACC_BRIDGE) != 0;
            return new MethodVisitor(ASM9) {
                @Override
                public void visitVarInsn(int opcode, int slot) {
                    switch (opcode) {
                        case ISTORE, LSTORE, FSTORE, DSTORE, ASTORE -> assignments++;
                    }
                }

                @Override
                public void visitMethodInsn(int opcode, String owner, String targetName, String targetDescriptor,
                                            boolean ownerIsInterface) {
                    branches++;
                    // При стирании типов или ковариантном возврате javac добавляет bridge-метод, который вызывает исходный метод.
                    if (bridge && owner.equals(className) && targetName.equals(name)) {
                        bridgeTargets.put(methodSignature, new MethodSignature(targetName, targetDescriptor));
                    }
                }

                @Override
                public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrap, Object... args) {
                    branches++;
                }

                @Override
                public void visitJumpInsn(int opcode, Label target) {
                    if ((opcode >= IFEQ && opcode <= IF_ACMPNE) || opcode == IFNULL || opcode == IFNONNULL) {
                        conditions++;
                    }
                }

                @Override
                public void visitTableSwitchInsn(int min, int max, Label defaultLabel, Label... labels) {
                    conditions++;
                }

                @Override
                public void visitLookupSwitchInsn(Label defaultLabel, int[] keys, Label[] labels) {
                    conditions++;
                }
            };
        }

        private ClassInfo toClassInfo() {
            return new ClassInfo(className, superName, interfaces, isInterface, fields, methods, bridgeTargets,
                    new Abc(assignments, branches, conditions));
        }
    }

    private record MethodSignature(String name, String descriptor) {}

    private record ClassInfo(
            String name, String superName, List<String> interfaces, boolean isInterface, int fields,
            Map<MethodSignature, Integer> methods, Map<MethodSignature, MethodSignature> bridgeTargets, Abc abc
    ) {}
}
