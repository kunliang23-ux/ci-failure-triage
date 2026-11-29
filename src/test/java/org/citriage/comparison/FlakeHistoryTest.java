package org.citriage.comparison;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.EnumMap;
import java.util.List;
import java.util.Optional;

import org.citriage.comparison.FlakeHistory.Outcome;
import org.citriage.comparison.FlakeHistory.Status;
import org.citriage.log.LogClassifier;
import org.citriage.log.LogGrouper;
import org.citriage.log.LogReader;
import org.citriage.report.JUnitXmlParser;
import org.citriage.report.ReportSource;
import org.citriage.storage.RunMetadata;
import org.citriage.storage.RunMetadata.Field;
import org.citriage.storage.RunMetadataFile;
import org.citriage.storage.SqliteRunRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FlakeHistoryTest {
    private static final String CASE = "<testcase classname=\"example.ProbeTest\" name=\"probe\">%s</testcase>";
    private static final String FAILURE = "<failure message=\"synthetic assertion\"/>";
    private static final String ERROR = "<error message=\"synthetic test error\"/>";
    private static final String SKIP = "<skipped/>";
    private static final String LOG = """
            [INFO] Running example.ProbeTest
            [ERROR] example.ProbeTest.probe -- Time elapsed: 0.001 s <<< FAILURE!
            org.opentest4j.AssertionFailedError: synthetic assertion
                at example.ProbeTest.probe(ProbeTest.java:5)
            """;

    @TempDir
    Path temp;

    @ParameterizedTest
    @EnumSource(value = Field.class, names = {"COMMIT", "REPOSITORY", "WORKFLOW", "JOB", "ENVIRONMENT", "OS",
            "ARCHITECTURE", "TOOLCHAIN", "DEPENDENCY_FINGERPRINT", "TEST_COMMAND", "TEST_CONFIGURATION"})
    void excludesAnyDifferentOrUnknownRequiredSetting(Field field) throws Exception {
        RunMetadata settings = settings();
        save("selected", suite("unit", CASE.formatted("")), settings);
        save("different", suite("unit", CASE.formatted(FAILURE)), changed(settings, field, "other value"));
        save("unknown", suite("unit", CASE.formatted(FAILURE)), changed(settings, field, "unknown"));
        save("omitted", suite("unit", CASE.formatted(FAILURE)), changed(settings, field, null));

        var history = read("selected");
        assertEquals(List.of("selected"), history.included().stream().map(FlakeHistory.Execution::id).toList());
        assertEquals(List.of(
                new FlakeHistory.Exclusion("different", List.of("Different " + field.name() + " from the selected run.")),
                new FlakeHistory.Exclusion("omitted", List.of("Unknown " + field.name() + " in this run.")),
                new FlakeHistory.Exclusion("unknown", List.of("Unknown " + field.name() + " in this run."))),
                history.excluded());
        assertEquals(Status.INSUFFICIENT_EVIDENCE, history.tests().get(0).status());
        assertEquals(1, history.tests().get(0).sampleSize());
    }

    @Test
    void incompleteSelectedSettingsStillShowItsOwnEvidence() throws Exception {
        RunMetadata settings = settings();
        save("selected", suite("unit", CASE.formatted(FAILURE)), changed(settings, Field.COMMIT, null));
        save("other", suite("unit", CASE.formatted("")), settings);

        var history = read("selected");
        assertEquals(List.of("Unknown COMMIT in the selected run."), history.excluded().get(0).reasons());
        var test = history.tests().get(0);
        assertEquals(Status.INSUFFICIENT_EVIDENCE, test.status());
        assertEquals(1, test.count(Outcome.FAILED));
        assertEquals("synthetic assertion", test.observations().get(0).xml().get(0).details().get(0).message().orElseThrow());
    }

    @Test
    void countsOutcomesSeparatelyAndKeepsLogOnlyJobsAndAmbiguousResultsOutOfSampleSize() throws Exception {
        RunMetadata settings = settings();
        save("pass", suite("unit", CASE.formatted("")), settings);
        save("fail", suite("unit", CASE.formatted(FAILURE)), changed(settings, Field.CONCLUSION, "FAILURE"));
        save("error", suite("unit", CASE.formatted(ERROR)), changed(settings, Field.CONCLUSION, "FAILURE"));
        save("skip", suite("unit", CASE.formatted(SKIP)), settings);
        save("duplicate", suite("unit", CASE.formatted("") + CASE.formatted(FAILURE)), settings);
        save("empty-report", suite("unit", ""), settings);
        saveLog("log-only", changed(settings, Field.CONCLUSION, "FAILURE"));

        var history = read("log-only");
        assertEquals(7, history.included().size());
        var test = history.tests().get(0);
        assertEquals(Status.OBSERVED_INCONSISTENT, test.status());
        assertEquals(3, test.sampleSize());
        assertEquals(1, test.count(Outcome.PASSED));
        assertEquals(1, test.count(Outcome.FAILED));
        assertEquals(1, test.count(Outcome.ERROR));
        assertEquals(1, test.count(Outcome.SKIPPED));
        assertEquals(2, test.count(Outcome.MISSING));
        assertEquals(1, test.count(Outcome.AMBIGUOUS));
        var duplicate = observation(test, "duplicate");
        assertEquals(2, duplicate.xml().size());
        assertEquals(Outcome.MISSING, observation(test, "log-only").outcome());
        assertTrue(observation(test, "log-only").logs().isEmpty());
    }

    @Test
    void completeSuitePathsDisambiguateAndUnqualifiedResultsCannotChooseBetweenThem() throws Exception {
        RunMetadata settings = settings();
        String first = suite("parent-a", suite("shared-leaf", CASE.formatted(FAILURE)));
        String second = suite("parent-b", suite("shared-leaf", CASE.formatted("")));
        save("both", "<testsuites>" + first + second + "</testsuites>", settings);
        saveLog("both", settings);
        save("first-only", suite("parent-a", suite("shared-leaf", CASE.formatted(FAILURE))), settings);
        save("second-only", second, settings);
        save("no-suite", "<testsuite>" + CASE.formatted("") + "</testsuite>", settings);

        var histories = read("both").tests();
        assertEquals(2, histories.size());
        var firstSuite = histories.get(0);
        var secondSuite = histories.get(1);
        assertEquals(List.of("parent-a", "shared-leaf"), firstSuite.test().suitePath());
        assertEquals(List.of("parent-b", "shared-leaf"), secondSuite.test().suitePath());
        assertEquals(Status.ONLY_FAILURES_OR_ERRORS, firstSuite.status());
        assertEquals(2, firstSuite.count(Outcome.FAILED));
        assertEquals(Status.ONLY_PASSES, secondSuite.status());
        assertEquals(2, secondSuite.count(Outcome.PASSED));
        for (var history : histories) {
            assertEquals(1, history.count(Outcome.AMBIGUOUS));
            assertEquals(1, history.count(Outcome.MISSING));
            assertTrue(observation(history, "both").logs().isEmpty(), "The log identity carries no suite path.");
        }
    }

    @Test
    void canResolveOneIncompleteSuiteAndRetainsUnknownClassesAsAmbiguousEvidence() throws Exception {
        RunMetadata settings = settings();
        save("named", suite("unit", CASE.formatted("")), settings);
        save("no-suite", "<testsuite>" + CASE.formatted(FAILURE) + "</testsuite>", settings);
        save("classless", suite("unit", """
                <testcase name="probe"><failure message="Unattributed failure"/></testcase>
                <testcase name="unidentified" />
                """), settings);

        var histories = read("named").tests();
        assertEquals(2, histories.size());
        var probe = histories.stream().filter(test -> test.test().identity().testName().equals("probe")).findFirst().orElseThrow();
        assertEquals(Status.OBSERVED_INCONSISTENT, probe.status());
        assertEquals(Outcome.FAILED, observation(probe, "no-suite").outcome());
        assertEquals(Outcome.AMBIGUOUS, observation(probe, "classless").outcome());
        var unidentified = histories.stream().filter(test -> test.test().identity().testName().equals("unidentified"))
                .findFirst().orElseThrow();
        assertEquals(Status.INSUFFICIENT_EVIDENCE, unidentified.status());
        assertEquals(0, unidentified.sampleSize());
        assertEquals(Outcome.AMBIGUOUS, observation(unidentified, "classless").outcome());
    }

    private static String suite(String name, String content) {
        return "<testsuite name=\"" + name + "\">" + content + "</testsuite>";
    }

    private static RunMetadata settings() throws Exception {
        return new RunMetadataFile().read(Path.of(FlakeHistoryTest.class
                .getResource("/fixtures/flake-history/settings.properties").toURI()));
    }

    private static RunMetadata changed(RunMetadata source, Field field, String value) {
        var settings = new EnumMap<Field, String>(source.values());
        if (value == null) {
            settings.remove(field);
        } else {
            settings.put(field, value);
        }
        return new RunMetadata(settings);
    }

    private void save(String id, String xml, RunMetadata settings) throws Exception {
        var report = new JUnitXmlParser().parse(new ReportSource("probe.xml", xml.getBytes(StandardCharsets.UTF_8)));
        repository().saveReport(Optional.of(id), settings, report);
    }

    private void saveLog(String id, RunMetadata settings) throws Exception {
        var log = new LogReader().decode(new ReportSource("build.log", LOG.getBytes(StandardCharsets.UTF_8)));
        var findings = new LogClassifier().classify(log);
        repository().saveLog(Optional.of(id), settings, log, findings, new LogGrouper().group(findings));
    }

    private FlakeHistory.Result read(String id) throws Exception {
        return new FlakeHistory().read(repository(), id);
    }

    private SqliteRunRepository repository() {
        return new SqliteRunRepository(temp.resolve("triage.sqlite"));
    }

    private static FlakeHistory.Observation observation(FlakeHistory.TestHistory history, String id) {
        return history.observations().stream().filter(observation -> observation.runId().equals(id)).findFirst().orElseThrow();
    }
}
