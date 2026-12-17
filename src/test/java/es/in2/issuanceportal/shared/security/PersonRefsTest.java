package es.in2.issuanceportal.shared.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PersonRefsTest {

    @Test
    void of_issuerAndSubject_isTheLowercaseHexSha256OfThePrefixAndBothSeparatedByNulBytes() {
        // Computed outside the service: printf 'eudistack-wallet-person\0<iss>\0<sub>' | openssl dgst -sha256
        assertThat(PersonRefs.of("https://verifier.example.test/issuer", "sub-0001"))
                .isEqualTo("f2fbf63177650fa390ec2277c6eab5ef73c351676a82bfd760a06b661ae114c6");
    }

    @Test
    void of_anyPair_matchesTheShapeTheWalletAccepts() {
        assertThat(PersonRefs.of("a", "b")).matches("[A-Za-z0-9_-]{16,128}");
    }

    @Test
    void of_boundaryBetweenIssuerAndSubjectMoved_givesAnotherReference() {
        assertThat(PersonRefs.of("ab", "c")).isNotEqualTo(PersonRefs.of("a", "bc"));
    }
}
