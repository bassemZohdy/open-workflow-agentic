package io.github.bassemzohdy.openworkflow.agentic.contracts.governance;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.bassemzohdy.openworkflow.agentic.contracts.governance.HumanTaskChange.Kind;
import io.github.bassemzohdy.openworkflow.agentic.contracts.id.Ulid;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.Subject;
import io.github.bassemzohdy.openworkflow.agentic.contracts.identity.SubjectKind;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class HumanTaskChangeTest {
    private static final Ulid ID = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAV");
    private static final Ulid TASK = Ulid.parse("01ARZ3NDEKTSV4RRFFQ69G5FAW");
    private static final Subject ALICE = new Subject(SubjectKind.USER, "alice");
    private static final Subject BOB = new Subject(SubjectKind.USER, "bob");

    @Test
    void exactRetriesMatchAndEveryFactChangesTheFingerprint() {
        HumanTaskChange original = new HumanTaskChange(ID, "tenant", TASK, 1, ALICE, Kind.REASSIGN, BOB, "private");
        assertEquals(original.fingerprint(),
                new HumanTaskChange(ID, "tenant", TASK, 1, ALICE, Kind.REASSIGN, BOB, "private").fingerprint());
        for (HumanTaskChange changed : List.of(
                new HumanTaskChange(TASK, "tenant", TASK, 1, ALICE, Kind.REASSIGN, BOB, "private"),
                new HumanTaskChange(ID, "other", TASK, 1, ALICE, Kind.REASSIGN, BOB, "private"),
                new HumanTaskChange(ID, "tenant", ID, 1, ALICE, Kind.REASSIGN, BOB, "private"),
                new HumanTaskChange(ID, "tenant", TASK, 2, ALICE, Kind.REASSIGN, BOB, "private"),
                new HumanTaskChange(ID, "tenant", TASK, 1, BOB, Kind.REASSIGN, BOB, "private"),
                new HumanTaskChange(ID, "tenant", TASK, 1, ALICE, Kind.DELEGATE, BOB, "private"),
                new HumanTaskChange(ID, "tenant", TASK, 1, ALICE, Kind.REASSIGN, ALICE, "private"),
                new HumanTaskChange(ID, "tenant", TASK, 1, ALICE, Kind.REASSIGN, BOB, "changed"),
                new HumanTaskChange(ID, "tenant", TASK, 1, ALICE, Kind.REASSIGN, BOB, null))) {
            assertNotEquals(original.fingerprint(), changed.fingerprint(), changed.toString());
        }
    }

    @Test
    void aRoutingRequestAndADecisionWithTheSameFactsAreDifferentRequests() {
        assertNotEquals(new HumanTaskChange(ID, "tenant", TASK, 1, ALICE, Kind.CANCEL, null, null).fingerprint(),
                new HumanDecision(ID, "tenant", TASK, 1, ALICE, HumanDecision.Outcome.REJECT, null).fingerprint());
    }

    @Test
    void theTextFormNamesNoPersonAndNoReason() {
        String text = new HumanTaskChange(ID, "tenant", TASK, 1, ALICE, Kind.REASSIGN, BOB, "private").toString();
        for (String secret : List.of("alice", "bob", "private", "tenant")) {
            assertFalse(text.contains(secret), secret);
        }
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anAssigneeIsNamedExactlyWhenTheKindNeedsOne(Kind kind) {
        new HumanTaskChange(ID, "tenant", TASK, 0, ALICE, kind, kind.namesAssignee() ? BOB : null, null);
        assertThrows(IllegalArgumentException.class, () -> new HumanTaskChange(ID, "tenant", TASK, 0, ALICE, kind,
                kind.namesAssignee() ? null : BOB, null));
    }

    @ParameterizedTest
    @EnumSource(value = SubjectKind.class, names = "USER", mode = EnumSource.Mode.EXCLUDE)
    void onlyPeopleAskAndOnlyPeopleAreAssigned(SubjectKind kind) {
        Subject other = new Subject(kind, "worker");
        assertThrows(IllegalArgumentException.class,
                () -> new HumanTaskChange(ID, "tenant", TASK, 0, other, Kind.CLAIM, null, null));
        assertThrows(IllegalArgumentException.class,
                () -> new HumanTaskChange(ID, "tenant", TASK, 0, ALICE, Kind.ASSIGN, other, null));
    }

    @Test
    void refusesTextThatCannotBeStoredExactly() {
        for (String reason : List.of(" ", "\uD800", "a\0b", "x".repeat(HumanTaskChange.MAX_REASON_LENGTH + 1))) {
            assertThrows(IllegalArgumentException.class,
                    () -> new HumanTaskChange(ID, "tenant", TASK, 0, ALICE, Kind.CANCEL, null, reason));
        }
        assertThrows(IllegalArgumentException.class, () -> new HumanTaskChange(ID, "tenant", TASK, 0, ALICE,
                Kind.ASSIGN, new Subject(SubjectKind.USER, "a\0b"), null));
        assertThrows(IllegalArgumentException.class,
                () -> new HumanTaskChange(ID, "tenant", TASK, -1, ALICE, Kind.CLAIM, null, null));
        assertThrows(NullPointerException.class,
                () -> new HumanTaskChange(null, "tenant", TASK, 0, ALICE, Kind.CLAIM, null, null));
    }
}
