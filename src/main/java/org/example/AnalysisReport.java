package org.example;

import java.util.List;

record AnalysisReport(
        String jar,
        ProjectMetrics project,
        List<ClassMetrics> classes,
        List<InterfaceMetrics> interfaces
) {
    record ProjectMetrics(
            int classCount,
            int interfaceCount,
            int maxInheritanceDepth,
            double averageInheritanceDepth,
            double averageOverriddenMethods,
            double averageFields,
            Abc abc
    ) {}

    record ClassMetrics(String name, int inheritanceDepth, int overriddenMethods, int fields, Abc abc) {}

    record InterfaceMetrics(String name, Abc abc) {}

    record Abc(long assignments, long branches, long conditions, double value) {
        Abc(long assignments, long branches, long conditions) {
            this(assignments, branches, conditions, Math.sqrt(
                    (double) assignments * assignments
                    + (double) branches * branches
                    + (double) conditions * conditions));
        }

        Abc plus(Abc other) {
            return new Abc(assignments + other.assignments, branches + other.branches,
                    conditions + other.conditions);
        }
    }
}
