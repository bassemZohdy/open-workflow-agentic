package io.github.bassemzohdy.openworkflow.agentic.resilience;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** An alert on a metric that nobody exports never fires, and looks as if all were well. */
@QuarkusTest
class WorkflowMetricsTest {

    private static final Pattern METRIC = Pattern.compile("(?:agentic|agroal)_[a-z_]+");
    private static final Pattern OUTCOME = Pattern.compile("(agentic_[a-z_]+)\\{[^}]*outcome=~?\"([a-z|]+)\"");

    @Test
    void theApplicationExportsWhatTheAlertsAndTheDashboardUseBeforeAnythingHasHappened() throws Exception {
        String exported = given().accept("text/plain").get("/q/metrics").then().statusCode(200).extract().asString();
        for (String file : new String[] {"workflow-rules.json", "workflow-dashboard.json"}) {
            var used = new ObjectMapper().readTree(Files.readString(assets().resolve(file))).findValuesAsText("expr");
            assertTrue(used.size() >= 5, file);
            for (String expression : used) {
                METRIC.matcher(expression).results().map(MatchResult::group).forEach(metric ->
                        assertTrue(exported.lines().anyMatch(line -> line.matches(metric + "[{ ].*")), metric));
                OUTCOME.matcher(expression).results().forEach(named -> Stream.of(named.group(2).split("\\|")).forEach(outcome ->
                        assertTrue(exported.lines().anyMatch(line -> line.startsWith(named.group(1) + "{")
                                && line.contains("outcome=\"" + outcome + "\"")), named.group(1) + " " + outcome)));
            }
        }
        var panels = new ObjectMapper().readTree(Files.readString(assets().resolve("workflow-dashboard.json"))).get("panels");
        for (var panel : panels) {
            String metric = METRIC.matcher(panel.at("/targets/0/expr").asText()).results().findFirst().orElseThrow().group();
            for (var named : panel.at("/fieldConfig/overrides")) {
                String label = "\"" + named.at("/matcher/options").asText() + "\"";
                assertTrue(exported.lines().anyMatch(line -> line.startsWith(metric + "{") && line.contains(label)), metric + " " + label);
            }
        }
    }

    private static Path assets() {
        Path folder = Path.of("").toAbsolutePath();
        while (folder != null && !Files.isDirectory(folder.resolve("deploy/observability"))) {
            folder = folder.getParent();
        }
        return folder.resolve("deploy/observability");
    }
}
