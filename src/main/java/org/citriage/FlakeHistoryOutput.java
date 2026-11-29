package org.citriage;

import java.io.PrintStream;
import java.util.List;
import java.util.Optional;

import org.citriage.comparison.FlakeHistory.Observation;
import org.citriage.comparison.FlakeHistory.Outcome;
import org.citriage.comparison.FlakeHistory.Result;
import org.citriage.comparison.FlakeHistory.TestHistory;
import org.citriage.report.TestIdentity;

import static org.citriage.CliDisplay.location;
import static org.citriage.CliDisplay.text;

final class FlakeHistoryOutput {
    private FlakeHistoryOutput() {
    }

    static void print(Result history, PrintStream out) {
        out.println("Flake history for run: " + text(history.selectedId()));
        out.println("Execution settings:");
        history.settings().forEach(setting -> out.println("  " + setting.field().name() + ": " + label(setting.value())));
        if (history.settings().stream().anyMatch(setting -> setting.value().isEmpty())) {
            out.println("Incomplete selected settings limit history to the selected execution.");
        }

        out.println("Included executions: " + history.included().size());
        for (var run : history.included()) {
            out.printf("  %s | attempt=%s | conclusion=%s | JUnit observations=%d%n", text(run.id()),
                    label(run.attempt()), label(run.conclusion()), run.junitObservations());
        }
        out.println("Excluded executions: " + history.excluded().size());
        for (var run : history.excluded()) {
            out.println("  " + text(run.id()));
            run.reasons().forEach(reason -> out.println("    - " + reason));
        }
        out.println("Test histories: " + history.tests().size());
        if (history.tests().isEmpty()) {
            out.println("INSUFFICIENT_EVIDENCE | No JUnit test observations in the included executions.");
        }
        history.tests().forEach(test -> printTest(test, out));
    }

    private static void printTest(TestHistory history, PrintStream out) {
        String status = switch (history.status()) {
            case OBSERVED_INCONSISTENT -> "OBSERVED_INCONSISTENT";
            case INSUFFICIENT_EVIDENCE -> "INSUFFICIENT_EVIDENCE";
            case ONLY_PASSES -> "only passes observed";
            case ONLY_FAILURES_OR_ERRORS -> "only failures or errors observed";
        };
        out.println();
        out.println(testName(history.test().identity(), history.test().suitePath()) + " | " + status);
        out.printf("  passed=%d failed=%d errored=%d skipped=%d missing=%d ambiguous=%d | sample size=%d%n",
                history.count(Outcome.PASSED), history.count(Outcome.FAILED), history.count(Outcome.ERROR),
                history.count(Outcome.SKIPPED), history.count(Outcome.MISSING), history.count(Outcome.AMBIGUOUS),
                history.sampleSize());
        history.observations().forEach(observation -> printObservation(observation, out));
    }

    private static void printObservation(Observation observation, PrintStream out) {
        out.println("  " + text(observation.runId()) + " | " + observation.outcome());
        for (var test : observation.xml()) {
            if (observation.outcome() == Outcome.AMBIGUOUS) {
                out.println("    Reported " + test.outcome() + " for " + testName(test.identity(), test.suitePath()));
            }
            out.println("    XML diagnostic location (approximate): " + location(test.location()));
            for (var detail : test.details()) {
                out.println("    " + detail.outcome() + " detail at " + location(detail.location()));
                detail.type().ifPresent(type -> out.println("      Type: " + text(type)));
                detail.message().ifPresent(message -> out.println("      Message: " + text(message)));
                detail.text().lines().forEach(line -> out.println("      " + text(line)));
            }
        }
        observation.logs().forEach(log -> CiTriageCli.printEvidence(log, "    ", out));
    }

    private static String testName(TestIdentity identity, List<String> suitePath) {
        String name = identity.className().filter(value -> !value.isBlank())
                .map(className -> className + "#" + identity.testName()).orElse(identity.testName() + " (unknown class)");
        String suite = suitePath.isEmpty() ? "unknown" : String.join(" / ", suitePath.stream()
                .map(part -> part.isBlank() ? "unknown" : part).toList());
        return text(name + " [suite " + suite + "]");
    }

    private static String label(Optional<String> value) {
        return value.map(CliDisplay::text).orElse("unknown");
    }
}
