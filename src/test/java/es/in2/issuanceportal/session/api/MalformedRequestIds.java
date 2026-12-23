package es.in2.issuanceportal.session.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Values that are no request id (design.md AD-26), for the tests of every operation that receives one. */
public final class MalformedRequestIds {

    /** The audit starter refuses an event with a value of this shape. */
    public static final String JWT = "eyJhbGciOiJub25lIn0.eyJzdWIiOiJ0ZXN0In0.c2lnbmF0dXJl";
    /** The JSONB column of the outbox does not admit the NUL character. */
    public static final String WITH_NUL = "ana\u0000lopez";
    public static final String EMAIL = "ana.request@example.test";
    public static final String DNI = "12345678Z";

    /** What must not reach an event nor a log. */
    public static final List<String> REVEALING = List.of(JWT, WITH_NUL, EMAIL, DNI);

    private static final List<String> ALMOST = List.of("r".repeat(64), "r".repeat(65), "r", "r0", "r01", "r10000",
            "r612345678", "r12345678", "1", "R1", "r1 ", " r1", "r1\n", "r1r2", "r-1", "r\u0661");

    private MalformedRequestIds() {
    }

    /** The revealing ones and those that almost have the format. */
    public static List<String> all() {
        return Stream.concat(REVEALING.stream(), ALMOST.stream()).toList();
    }

    /** The {@code RequestReference} body with this value, escaped: a raw NUL would only be invalid JSON. */
    public static String body(String requestId) {
        try {
            return new ObjectMapper().writeValueAsString(Map.of("request_id", requestId));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
