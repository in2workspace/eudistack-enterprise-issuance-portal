package es.in2.issuanceportal.shared.tenant;

import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A tenant identifier, valid by construction. The schema and the role it maps to are the platform SDK's business:
 * the SQL of this service never names a tenant schema, the transaction's search_path does.
 */
public record TenantId(String value) {

    private static final Pattern VALID = Pattern.compile("^[a-z0-9_-]+$");

    public TenantId {
        if (value == null || !VALID.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid tenant identifier");
        }
    }

    /** Normalises a candidate to lowercase and returns it only when it is a valid identifier. */
    public static Optional<TenantId> parse(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return Optional.empty();
        }
        String normalised = candidate.trim().toLowerCase(Locale.ROOT);
        return VALID.matcher(normalised).matches() ? Optional.of(new TenantId(normalised)) : Optional.empty();
    }

    @Override
    public String toString() {
        return value;
    }
}
