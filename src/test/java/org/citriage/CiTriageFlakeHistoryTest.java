package org.citriage;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CiTriageFlakeHistoryTest {
    @TempDir
    Path temp;

    @Test
    void countsIdenticalReportsAcrossRunsAndReopensOriginalFailureAfterARetry() throws Exception {
        Path db = temp.resolve("synthetic history.sqlite");
        Path failing = copyFixture("intermittent-failure.xml");
        Path passing = copyFixture("intermittent-pass.xml");
        Path log = copyFixture("intermittent-failure.log");
        Path metadata = copyFixture("settings.properties");
        String[] first = importArguments(failing, "execution-01", db, metadata);
        assertOutput(invoke(first), "artifact saved");
        assertOutput(invoke("import-log", log.toString(), "--db", db.toString(), "--run-id", "execution-01"), "artifact saved");
        assertOutput(invoke(importArguments(passing, "execution-02", db, metadata)), "artifact saved");
        assertOutput(invoke(importArguments(passing, "execution-03", db, metadata)), "artifact saved");
        String[] history = {"flake-history", "execution-03", "--db", db.toString()};
        Result initial = invoke(history);
        assertOutput(initial, "Included executions: 3", "Excluded executions: 0",
                "example.RetryTest#intermittent [suite synthetic-unit] | OBSERVED_INCONSISTENT",
                "passed=2 failed=1 errored=0 skipped=0 missing=0 ambiguous=0 | sample size=3",
                "passingControl [suite synthetic-unit] | only passes observed",
                "failingControl [suite synthetic-unit] | only failures or errors observed",
                "execution-01 | FAILED", "execution-03 | PASSED",
                "XML diagnostic location (approximate): intermittent-failure.xml:",
                "Message: Synthetic intermittent failure", "Evidence: intermittent-failure.log:2-4",
                "3 | org.opentest4j.AssertionFailedError");
        assertFalse(initial.out().contains(temp.toString()));

        assertOutput(invoke(first), "artifact already saved");
        Files.delete(failing);
        Files.delete(passing);
        Files.delete(log);
        Files.delete(metadata);
        byte[] before = Files.readAllBytes(db);
        assertEquals(initial, invoke(history));
        assertArrayEquals(before, Files.readAllBytes(db));
    }

    @Test
    void anExecutionWithNoTestReportHasInsufficientEvidence() throws Exception {
        Path db = temp.resolve("empty.sqlite");
        assertOutput(invoke("import-log", copyFixture("intermittent-failure.log").toString(), "--db", db.toString(),
                "--run-id", "log-only", "--metadata", copyFixture("settings.properties").toString()), "artifact saved");
        assertOutput(invoke("flake-history", "log-only", "--db", db.toString()),
                "JUnit observations=0", "Test histories: 0", "INSUFFICIENT_EVIDENCE");
    }

    @Test
    void reportsMissingDatabaseAndRunWithoutCreatingAnything() throws Exception {
        Path db = temp.resolve("triage.sqlite");
        assertError(invoke("flake-history", "missing", "--db", db.toString()), 1, "Database does not exist");
        assertFalse(Files.exists(db));
        assertOutput(invoke(importArguments(copyFixture("intermittent-pass.xml"), "present", db,
                copyFixture("settings.properties"))), "artifact saved");
        byte[] before = Files.readAllBytes(db);
        assertError(invoke("flake-history", "missing", "--db", db.toString()), 1, "Run 'missing' does not exist");
        assertArrayEquals(before, Files.readAllBytes(db));
    }

    @ParameterizedTest
    @MethodSource("invalidArguments")
    void validatesArgumentsBeforeReadingTheDatabase(String[] args, String message) {
        Result result = invoke(args);
        assertError(result, 2, message);
        assertTrue(result.err().contains("--help"));
    }

    static Stream<Arguments> invalidArguments() {
        return Stream.of(
                Arguments.of(new String[]{"flake-history"}, "requires a run ID"),
                Arguments.of(new String[]{"flake-history", "selected"}, "requires --db"),
                Arguments.of(new String[]{"flake-history", "selected", "--db"}, "--db requires a value"),
                Arguments.of(new String[]{"flake-history", "selected", "--db", "a", "--db", "b"}, "only once"),
                Arguments.of(new String[]{"flake-history", "selected", "--db", "a", "--group"}, "Unknown flake-history option"));
    }

    private Path copyFixture(String name) throws Exception {
        Path source = Path.of(getClass().getResource("/fixtures/flake-history/" + name).toURI());
        return Files.copy(source, temp.resolve(name));
    }

    private static String[] importArguments(Path report, String id, Path db, Path metadata) {
        return new String[]{"import-junit", report.toString(), "--db", db.toString(), "--run-id", id,
                "--metadata", metadata.toString()};
    }

    private static Result invoke(String... args) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        try (var out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
             var err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            return new Result(CiTriageCli.run(args, out, err), stdout.toString(StandardCharsets.UTF_8),
                    stderr.toString(StandardCharsets.UTF_8));
        }
    }

    private static void assertOutput(Result result, String... fragments) {
        assertEquals(0, result.code(), result.err());
        assertEquals("", result.err());
        for (String fragment : fragments) {
            assertTrue(result.out().contains(fragment), result::out);
        }
    }

    private static void assertError(Result result, int code, String fragment) {
        assertEquals(code, result.code());
        assertEquals("", result.out());
        assertTrue(result.err().contains(fragment), result::err);
    }

    private record Result(int code, String out, String err) {
    }
}
