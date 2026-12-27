package io.github.bassemzohdy.openworkflow.agentic.runtime.api.problem;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.bassemzohdy.openworkflow.agentic.contracts.api.ProblemDetail;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.StoreUnavailableException;
import jakarta.ws.rs.NotFoundException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

class ProblemDetailMapperTest {

    @Test
    void clientErrorKeepsItsStatusAndMessage() {
        ProblemDetail problem = ProblemDetailMapper.toProblem(new NotFoundException("no such path"));
        assertEquals(404, problem.status());
        assertEquals("Not Found", problem.title());
        assertEquals("no such path", problem.detail());
    }

    /** Under load there can be hundreds of refused requests in a second. */
    @Test
    void whatTheApplicationRefusesOnPurposeIsLoggedInOneLine() {
        List<LogRecord> lines = new ArrayList<>();
        var handler = new Handler() {
            @Override
            public void publish(LogRecord line) {
                lines.add(line);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        Logger logger = Logger.getLogger(ProblemDetailMapper.class.getName());
        logger.addHandler(handler);
        try {
            assertEquals(503, new ProblemDetailMapper().toResponse(new ProblemException(503, "too much to do")).getStatus());
            assertEquals(500, new ProblemDetailMapper().toResponse(new IllegalStateException("a fault")).getStatus());
        } finally {
            logger.removeHandler(handler);
        }
        assertEquals(2, lines.size());
        assertNull(lines.get(0).getThrown());
        assertEquals(Level.WARNING, lines.get(0).getLevel());
        assertTrue(lines.get(0).getMessage().contains("too much to do"), lines.get(0).getMessage());
        assertNotNull(lines.get(1).getThrown(), "a fault needs its stack trace");
    }

    @Test
    void serverErrorHidesItsMessage() {
        ProblemDetail problem = ProblemDetailMapper.toProblem(new IllegalStateException("db password is wrong"));
        assertEquals(500, problem.status());
        assertEquals(ProblemDetailMapper.GENERIC_SERVER_DETAIL, problem.detail());
        assertFalse(problem.detail().contains("password"));
    }

    @Test
    void aDatabaseThatIsNotAvailableIsNoFaultOfTheRequest() {
        ProblemDetail problem = ProblemDetailMapper.toProblem(new StoreUnavailableException("db password is wrong", null));
        assertEquals(503, problem.status());
        assertEquals("Service Unavailable", problem.title());
        assertEquals("the database is not available; send the same request again", problem.detail());
    }

    @Test
    void bodyCarriesRfc9457MembersAndTheCorrelationIdAtTopLevel() {
        ProblemDetail problem = ProblemDetail.of(404, "Not Found", "no such path");
        Map<String, Object> body = ProblemDetailMapper.toBody(problem, "req-7");
        assertEquals("about:blank", body.get("type"));
        assertEquals("Not Found", body.get("title"));
        assertEquals(404, body.get("status"));
        assertEquals("no such path", body.get("detail"));
        assertEquals("req-7", body.get("correlationId"));
        assertFalse(body.containsKey("instance"));
    }

    @Test
    void bodyOmitsTheCorrelationIdWhenThereIsNone() {
        Map<String, Object> body = ProblemDetailMapper.toBody(ProblemDetail.of(400, "Bad Request", null), null);
        assertFalse(body.containsKey("correlationId"));
        assertFalse(body.containsKey("detail"));
        assertTrue(body.containsKey("status"));
    }
}
