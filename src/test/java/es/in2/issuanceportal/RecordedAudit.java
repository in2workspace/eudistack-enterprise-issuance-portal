package es.in2.issuanceportal;

import org.mockito.Mockito;

import java.util.Arrays;
import java.util.List;

/**
 * What a spied audit trail was asked to record. The integration tests run without the audit starter, where the
 * trails keep nothing, so they spy on the trail to see the events.
 */
public final class RecordedAudit {

    private RecordedAudit() {
    }

    /** The events of one type, in the order they were recorded. */
    public static <T> List<T> events(Object spiedTrail, Class<T> type) {
        return Mockito.mockingDetails(spiedTrail).getInvocations().stream()
                .flatMap(invocation -> Arrays.stream(invocation.getArguments()))
                .filter(type::isInstance)
                .map(type::cast)
                .toList();
    }
}
