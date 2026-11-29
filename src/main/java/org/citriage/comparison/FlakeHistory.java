package org.citriage.comparison;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.citriage.log.LogEvidence;
import org.citriage.report.TestCaseResult;
import org.citriage.report.TestIdentity;
import org.citriage.storage.RunMetadata;
import org.citriage.storage.RunMetadata.Field;
import org.citriage.storage.SavedRun;
import org.citriage.storage.SqliteRunRepository;
import org.citriage.storage.SqliteRunRepository.ReadSnapshot;

import static org.citriage.comparison.TestObservations.completeSuitePath;
import static org.citriage.comparison.TestObservations.knownClass;
import static org.citriage.comparison.TestObservations.suitesCouldMatch;

/** Describes repeated JUnit outcomes under the same declared execution settings. */
public final class FlakeHistory {
    private static final List<Field> REQUIRED_SETTINGS = Stream.concat(Stream.of(Field.COMMIT),
            RunComparison.COMPATIBILITY_FIELDS.stream()).toList();

    public Result read(SqliteRunRepository repository, String selectedId) throws SQLException {
        return repository.readSnapshot(snapshot -> read(snapshot, selectedId));
    }

    private static Result read(ReadSnapshot snapshot, String selectedId) throws SQLException {
        var metadata = new TreeMap<>(snapshot.metadataByRun());
        RunMetadata selected = metadata.get(selectedId);
        if (selected == null) {
            throw new SQLException("Run '" + selectedId + "' does not exist.");
        }
        List<Setting> settings = REQUIRED_SETTINGS.stream()
                .map(field -> new Setting(field, selected.knownValue(field))).toList();
        var included = new ArrayList<RunObservations>();
        var excluded = new ArrayList<Exclusion>();
        for (var run : metadata.entrySet()) {
            String id = run.getKey();
            List<String> reasons = selectedId.equals(id) ? List.of() : differences(settings, run.getValue());
            if (reasons.isEmpty()) {
                included.add(observations(snapshot.findRun(id)
                        .orElseThrow(() -> new SQLException("Run '" + id + "' does not exist."))));
            } else {
                excluded.add(new Exclusion(id, reasons));
            }
        }
        return new Result(selectedId, settings, included.stream().map(RunObservations::execution).toList(),
                excluded, histories(included));
    }

    private static List<String> differences(List<Setting> selected, RunMetadata candidate) {
        var reasons = new ArrayList<String>();
        for (Setting setting : selected) {
            Field field = setting.field();
            Optional<String> value = candidate.knownValue(field);
            if (setting.value().isEmpty() || value.isEmpty()) {
                String where = setting.value().isEmpty() && value.isEmpty()
                        ? "both runs" : setting.value().isEmpty() ? "the selected run" : "this run";
                reasons.add("Unknown " + field.name() + " in " + where + ".");
            } else if (!setting.value().equals(value)) {
                reasons.add("Different " + field.name() + " from the selected run.");
            }
        }
        return reasons;
    }

    private static RunObservations observations(SavedRun run) {
        var tests = new TestObservations(run);
        var evidence = new HashMap<TestCaseResult, List<LogEvidence>>();
        for (var log : run.logs()) {
            for (var finding : log.findings()) {
                finding.testIdentity().flatMap(tests::linkLogTest).ifPresent(test ->
                        evidence.computeIfAbsent(test, ignored -> new ArrayList<>()).add(finding.evidence()));
            }
        }
        var execution = new Execution(run.id(), run.metadata().knownValue(Field.ATTEMPT),
                run.metadata().knownValue(Field.CONCLUSION), tests.executions().size());
        return new RunObservations(execution, tests, evidence);
    }

    private static List<TestHistory> histories(List<RunObservations> runs) {
        List<TestKey> keys = testKeys(runs);
        var suiteCounts = keys.stream().collect(Collectors.groupingBy(TestKey::identity, Collectors.counting()));
        var histories = new ArrayList<TestHistory>();
        for (TestKey key : keys) {
            boolean needsSuite = suiteCounts.get(key.identity()) > 1;
            var counts = new EnumMap<Outcome, Integer>(Outcome.class);
            var observations = new ArrayList<Observation>();
            for (RunObservations run : runs) {
                Observation observation = observe(key, needsSuite, run);
                observations.add(observation);
                counts.merge(observation.outcome(), 1, Integer::sum);
            }
            histories.add(new TestHistory(key, observations, counts));
        }
        return histories;
    }

    private static List<TestKey> testKeys(List<RunObservations> runs) {
        var named = new LinkedHashMap<TestIdentity, Set<List<String>>>();
        var unknownClass = new ArrayList<TestCaseResult>();
        for (RunObservations run : runs) {
            for (TestCaseResult test : run.tests().executions()) {
                if (knownClass(test.identity()).isPresent()) {
                    addSuite(named, test.identity(), completeSuitePath(test));
                } else {
                    unknownClass.add(test);
                }
            }
        }

        var keys = new ArrayList<>(keysForSuites(named));
        var keysByName = keys.stream().collect(Collectors.groupingBy(key -> key.identity().testName()));
        var unresolved = new LinkedHashMap<TestIdentity, Set<List<String>>>();
        for (TestCaseResult test : unknownClass) {
            List<String> path = completeSuitePath(test);
            if (keysByName.getOrDefault(test.name(), List.of()).stream()
                    .noneMatch(key -> suitesCouldMatch(key.suitePath(), path))) {
                addSuite(unresolved, new TestIdentity(Optional.empty(), test.name()), path);
            }
        }
        keys.addAll(keysForSuites(unresolved));
        keys.sort(Comparator.comparing((TestKey key) -> key.identity().className().orElse(""))
                .thenComparing(key -> key.identity().testName()));
        return keys;
    }

    private static void addSuite(Map<TestIdentity, Set<List<String>>> suites, TestIdentity identity,
                                 List<String> suitePath) {
        Set<List<String>> paths = suites.computeIfAbsent(identity, ignored -> new LinkedHashSet<>());
        if (!suitePath.isEmpty()) {
            paths.add(suitePath);
        }
    }

    private static List<TestKey> keysForSuites(Map<TestIdentity, Set<List<String>>> suites) {
        return suites.entrySet().stream().flatMap(entry -> entry.getValue().isEmpty()
                ? Stream.of(new TestKey(entry.getKey(), List.of()))
                : entry.getValue().stream().map(path -> new TestKey(entry.getKey(), path))).toList();
    }

    private static Observation observe(TestKey key, boolean needsSuite, RunObservations run) {
        String id = run.execution().id();
        List<TestCaseResult> matches = run.tests().possibleMatches(key.identity(), key.suitePath());
        boolean hasClass = key.identity().className().isPresent();
        if (!hasClass) {
            matches = matches.stream().filter(test -> knownClass(test.identity()).isEmpty()).toList();
        }
        if (matches.isEmpty()) {
            return new Observation(id, Outcome.MISSING, List.of(), List.of());
        }
        TestCaseResult test = matches.get(0);
        if (matches.size() != 1 || !hasClass || knownClass(test.identity()).isEmpty()
                || needsSuite && completeSuitePath(test).isEmpty()) {
            return new Observation(id, Outcome.AMBIGUOUS, matches, List.of());
        }
        Outcome outcome = switch (test.outcome()) {
            case PASSED -> Outcome.PASSED;
            case FAILED -> Outcome.FAILED;
            case ERROR -> Outcome.ERROR;
            case SKIPPED -> Outcome.SKIPPED;
        };
        return new Observation(id, outcome, matches, run.logEvidence().getOrDefault(test, List.of()));
    }

    private record RunObservations(Execution execution, TestObservations tests,
                                   Map<TestCaseResult, List<LogEvidence>> logEvidence) {
    }

    public enum Outcome { PASSED, FAILED, ERROR, SKIPPED, MISSING, AMBIGUOUS }

    public enum Status { OBSERVED_INCONSISTENT, INSUFFICIENT_EVIDENCE, ONLY_PASSES, ONLY_FAILURES_OR_ERRORS }

    public record TestKey(TestIdentity identity, List<String> suitePath) {
        public TestKey {
            suitePath = List.copyOf(suitePath);
        }
    }

    public record Observation(String runId, Outcome outcome, List<TestCaseResult> xml, List<LogEvidence> logs) {
        public Observation {
            xml = List.copyOf(xml);
            logs = List.copyOf(logs);
        }
    }

    public record TestHistory(TestKey test, List<Observation> observations, Map<Outcome, Integer> counts) {
        public TestHistory {
            observations = List.copyOf(observations);
            counts = Map.copyOf(counts);
        }

        public int count(Outcome outcome) {
            return counts.getOrDefault(outcome, 0);
        }

        public int sampleSize() {
            return count(Outcome.PASSED) + count(Outcome.FAILED) + count(Outcome.ERROR);
        }

        public Status status() {
            int sampleSize = sampleSize();
            int passes = count(Outcome.PASSED);
            if (sampleSize < 2) {
                return Status.INSUFFICIENT_EVIDENCE;
            }
            if (passes > 0 && passes < sampleSize) {
                return Status.OBSERVED_INCONSISTENT;
            }
            return passes > 0 ? Status.ONLY_PASSES : Status.ONLY_FAILURES_OR_ERRORS;
        }
    }

    public record Setting(Field field, Optional<String> value) {
    }

    public record Execution(String id, Optional<String> attempt, Optional<String> conclusion, int junitObservations) {
    }

    public record Exclusion(String id, List<String> reasons) {
        public Exclusion {
            reasons = List.copyOf(reasons);
        }
    }

    public record Result(String selectedId, List<Setting> settings, List<Execution> included,
                         List<Exclusion> excluded, List<TestHistory> tests) {
        public Result {
            settings = List.copyOf(settings);
            included = List.copyOf(included);
            excluded = List.copyOf(excluded);
            tests = List.copyOf(tests);
        }
    }
}
