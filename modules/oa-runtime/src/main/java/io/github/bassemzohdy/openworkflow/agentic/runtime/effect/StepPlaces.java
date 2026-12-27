package io.github.bassemzohdy.openworkflow.agentic.runtime.effect;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepOccurrences.Around;
import io.github.bassemzohdy.openworkflow.agentic.runtime.lifecycle.persistence.StepOccurrences.Earlier;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds out from a definition whether each run of a step has exactly one run of an earlier step to undo. A loop around only
 * the earlier one has many, a parallel branch may not have come to it, and a step that leads back can leave one out.
 */
final class StepPlaces {

    private enum Kind { WORKFLOW, GROUP, ATTEMPT, HANDLING, BRANCHES, LOOP }

    /**
     * One list of steps on the way to a step.
     *
     * @param around what the engine records as the step around the list
     * @param index  which step of the list is on the way
     */
    private record Level(Kind kind, String around, String position, JsonNode steps, int index) {
    }

    private StepPlaces() {
    }

    /** @throws IllegalArgumentException if a run of the later step does not belong to one run of the earlier one */
    static Earlier earlier(JsonNode definition, String earlier, String later) {
        List<Level> one = way(definition, earlier);
        List<Level> other = way(definition, later);
        int level = 0;
        while (one.get(level).position().equals(other.get(level).position())
                && one.get(level).index() == other.get(level).index()) {
            level++;
        }
        boolean caught = !one.get(level).position().equals(other.get(level).position());
        if (caught ? other.get(level).kind() != Kind.HANDLING
                : one.get(level).kind() == Kind.BRANCHES || one.get(level).index() > other.get(level).index()) {
            throw new IllegalArgumentException("it does not run after that step in each case");
        }
        List<Around> inside = new ArrayList<>();
        for (Level list : one.subList(level, one.size())) {
            requireNoWayBack(list);
            if (list != one.get(level)) {
                switch (list.kind()) {
                    case GROUP -> inside.add(new Around(list.around(), ""));
                    case ATTEMPT -> inside.add(new Around(list.around(), "try"));
                    default -> throw new IllegalArgumentException(
                            "that step is in a loop, a parallel branch or a \"catch\" that this one is not in");
                }
            }
        }
        // The first list is that of the workflow, which the engine does not record as one around the step.
        return new Earlier(earlier, caught ? level - 1 : level, caught, inside);
    }

    private static List<Level> way(JsonNode definition, String position) {
        String[] names = position.split("/");
        List<Level> way = new ArrayList<>();
        JsonNode around = definition;
        String at = "";
        for (int i = 0; i < names.length; ) {
            String prefix = at.isEmpty() ? "" : at + "/";
            Kind kind;
            String recorded;
            String list;
            JsonNode steps;
            if (names[i].equals("do")) {
                kind = at.isEmpty() ? Kind.WORKFLOW : around.has("for") ? Kind.LOOP : Kind.GROUP;
                list = prefix + "do";
                recorded = list; // As for a try, the engine records the position of the list and not that of the step.
                steps = around.path("do");
                i++;
            } else if (names[i].equals("try")) {
                kind = Kind.ATTEMPT;
                list = prefix + "try";
                recorded = list;
                steps = around.path("try");
                i++;
            } else if (names[i].equals("catch")) {
                kind = Kind.HANDLING;
                list = prefix + "catch/do";
                recorded = prefix + "try";
                steps = around.path("catch").path("do");
                i += 2;
            } else if (names[i].equals("fork")) {
                kind = Kind.BRANCHES;
                list = prefix + "fork/branches";
                recorded = at;
                steps = around.path("fork").path("branches");
                i += 2;
            } else {
                throw new IllegalArgumentException("the place of the step " + position + " is not supported");
            }
            int index = Integer.parseInt(names[i]);
            way.add(new Level(kind, recorded, list, steps, index));
            around = steps.path(index).path(names[i + 1]);
            at = list + "/" + names[i] + "/" + names[i + 1];
            i += 2;
        }
        return way;
    }

    /** Otherwise a step can run more often than those after it, and be left out in a later round. */
    private static void requireNoWayBack(Level list) {
        List<String> names = new ArrayList<>();
        list.steps().forEach(step -> names.add(step.fieldNames().next()));
        for (int i = 0; i < names.size(); i++) {
            JsonNode step = list.steps().get(i).path(names.get(i));
            List<String> targets = new ArrayList<>(List.of(step.path("then").asText()));
            step.path("switch").forEach(cases -> cases.forEach(single -> targets.add(single.path("then").asText())));
            for (String target : targets) {
                int next = names.indexOf(target);
                if (next >= 0 && next <= i) {
                    throw new IllegalArgumentException("the step " + names.get(i) + " leads back to " + target);
                }
            }
        }
    }
}
