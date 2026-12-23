package es.in2.issuanceportal.shared.audit;

import com.eudistack.auditoria.domain.AuditDraft;
import com.eudistack.auditoria.domain.AuditFact;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The category {@code issuance_portal} of the audit catalogue 2.7.0, to check what the portal stages against it
 * (AC-05): the event type and its action, the vocabulary of results and reasons, and the details each type declares
 * and requires. What the API rejects is lost, so a mistake here is only seen as missing events.
 */
public final class IssuancePortalCatalogue {

    public static final String VERSION = "2.7.0";

    private static final String RESOURCE = "catalogue/issuance-portal-2.7.0.yaml";
    private static final String SUCCESS = "Success";
    private static final String RESULT = "result";
    private static final String REASON = "reason";
    private static final String DETAILS = "details";
    private static final String REQUIRED = "required";
    private static final Set<String> CANONICAL_FIELDS = Set.of("event_id", "event_type", "event_version",
            "occurred_at", "tenant", "organization", "source", "actor", "action", "resource", RESULT, REASON,
            "correlation_id", DETAILS);
    private static final Set<String> REQUIRED_FIELDS = Set.of("event_id", "event_type", "event_version",
            "occurred_at", "tenant", "source", "actor", "action", "resource", RESULT, "correlation_id", DETAILS);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, Object> EVENTS = load();

    private IssuancePortalCatalogue() {
    }

    /** What an adapter hands to the starter: the type, the action, the resource, the outcome and the details. */
    public static void assertConforms(AuditDraft draft) {
        AuditFact fact = draft.fact();
        assertThat(fact.resource()).as("resource of %s", fact.eventType()).matches("[a-z-]+:.+");
        assertThat(violations(fact.eventType(), fact.action(), draft.result().wireValue(), draft.reason(),
                fact.details())).as("catalogue %s violations of %s", VERSION, fact.eventType()).isEmpty();
    }

    /** What the outbox keeps: the whole event, as the dispatcher sends it. */
    @SuppressWarnings("unchecked")
    public static void assertConforms(JsonNode event) {
        List<String> fields = new ArrayList<>();
        event.fieldNames().forEachRemaining(fields::add);
        assertThat(fields).as("fields of the event").isSubsetOf(CANONICAL_FIELDS).containsAll(REQUIRED_FIELDS);
        assertThat(event.get("event_version").asText()).isEqualTo(VERSION);
        String eventType = event.get("event_type").asText();
        assertThat(violations(eventType, event.get("action").asText(), event.get(RESULT).asText(),
                event.path(REASON).asText(null), JSON.convertValue(event.get(DETAILS), Map.class)))
                .as("catalogue %s violations of %s", VERSION, eventType).isEmpty();
    }

    /** Everything that makes the catalogue reject an event with these values; empty when it accepts it. */
    @SuppressWarnings("unchecked")
    public static List<String> violations(String eventType, String action, String result, String reason,
                                          Map<String, Object> details) {
        if (!(EVENTS.get(eventType) instanceof Map<?, ?> found)) {
            return List.of(eventType + " is not an event of the category");
        }
        Map<String, Object> spec = (Map<String, Object>) found;
        List<String> violations = new ArrayList<>();
        if (!action.equals(spec.get("action"))) {
            violations.add("action " + action + " is not " + spec.get("action"));
        }
        if (!((List<String>) spec.get("results")).contains(result)) {
            violations.add("result " + result + " is not one of " + spec.get("results"));
        }
        violations.addAll(reasonViolations(result, reason, (Map<String, String>) spec.getOrDefault("reasons", Map.of())));
        violations.addAll(detailViolations(result, reason, (Map<String, Object>) spec.getOrDefault(DETAILS, Map.of()),
                details));
        return violations;
    }

    private static List<String> reasonViolations(String result, String reason, Map<String, String> reasons) {
        if (SUCCESS.equals(result)) {
            return reason == null ? List.of() : List.of("a Success has no reason, and this one has " + reason);
        }
        if (reason == null) {
            return List.of("result " + result + " needs a reason");
        }
        if (!result.equals(reasons.get(reason))) {
            return List.of("reason " + reason + " is not a reason of " + result);
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private static List<String> detailViolations(String result, String reason, Map<String, Object> declared,
                                                 Map<String, Object> details) {
        List<String> violations = new ArrayList<>();
        new TreeSet<>(details.keySet()).stream().filter(name -> !declared.containsKey(name))
                .forEach(name -> violations.add("detail " + name + " is not declared"));
        declared.forEach((name, rule) -> {
            Map<String, Object> declaration = (Map<String, Object>) rule;
            Object value = details.get(name);
            if (value == null) {
                if (isRequired(declaration.get(REQUIRED), result, reason)) {
                    violations.add("detail " + name + " is required");
                }
            } else if (!hasType(declaration, value)) {
                violations.add("detail " + name + " is not a valid " + declaration.get("type"));
            }
        });
        return violations;
    }

    /** {@code required} is a flag, or a condition on the result or the reason joined by {@code or}. */
    private static boolean isRequired(Object required, String result, String reason) {
        if (required instanceof Boolean flag) {
            return flag;
        }
        return required instanceof String condition && Arrays.stream(condition.split(" or "))
                .anyMatch(term -> holds(term.trim(), result, reason));
    }

    private static boolean holds(String term, String result, String reason) {
        String[] sides = term.split(" == ");
        String actual = switch (sides[0]) {
            case RESULT -> result;
            case REASON -> reason;
            default -> throw new IllegalStateException("Condition not supported by this check: " + term);
        };
        return sides[1].equals(actual);
    }

    @SuppressWarnings("unchecked")
    private static boolean hasType(Map<String, Object> declaration, Object value) {
        return switch (String.valueOf(declaration.get("type"))) {
            case "string" -> value instanceof String text && !text.isBlank();
            case "integer" -> value instanceof Integer || value instanceof Long;
            case "boolean" -> value instanceof Boolean;
            case "uuid" -> value instanceof UUID || value instanceof String text && isUuid(text);
            case "enum" -> value instanceof String text && ((List<String>) declaration.get("values")).contains(text);
            default -> throw new IllegalStateException("Type not supported by this check: " + declaration);
        };
    }

    private static boolean isUuid(String text) {
        try {
            UUID.fromString(text);
            return true;
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load() {
        try (InputStream stream = IssuancePortalCatalogue.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (stream == null) {
                throw new IllegalStateException(RESOURCE + " is missing");
            }
            return (Map<String, Object>) new Yaml().<Map<String, Object>>load(stream).get("events");
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + RESOURCE, e);
        }
    }
}
