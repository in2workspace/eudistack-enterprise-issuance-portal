package es.in2.issuanceportal.session.infrastructure.persistence;

import es.in2.issuanceportal.AdminDatabase;
import es.in2.issuanceportal.TestcontainersConfiguration;
import es.in2.issuanceportal.session.Holders;
import es.in2.issuanceportal.session.api.Section;
import es.in2.issuanceportal.session.application.port.PersonalDataCipher;
import es.in2.issuanceportal.shared.tenant.TenantId;
import es.in2.issuanceportal.shared.tenant.TestTenants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The cipher may call KMS: a caller without a transaction of its own must not hold a pooled connection while it does
 * (EUD-381 review, W2).
 */
@SpringBootTest
@Import(TestcontainersConfiguration.class)
class JdbcJourneySessionsTransactionIT {

    private static final TenantId SANDBOX = new TenantId("sandbox");

    @Autowired
    private JdbcClient pool;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private AdminDatabase jdbc;

    @Test
    @DisplayName("NFR — writeAndRead_callerWithoutTransaction_encryptAndDecryptOutsideAnyTransaction")
    void writeAndRead_callerWithoutTransaction_encryptAndDecryptOutsideAnyTransaction() {
        RecordingCipher cipher = new RecordingCipher();
        JdbcJourneySessions sessions = new JdbcJourneySessions(pool, cipher, transactions);
        UUID journey = newJourney();

        String read = TestTenants.as(SANDBOX, () -> {
            sessions.open(SANDBOX, Holders.next(), journey);
            sessions.write(SANDBOX, journey, Section.IDENTITY, "{\"dni\":\"12345678Z\"}");
            return sessions.read(SANDBOX, journey, Section.IDENTITY).orElseThrow();
        });

        assertThat(read).isEqualTo("{\"dni\":\"12345678Z\"}");
        assertThat(cipher.calledInTransaction).containsExactly(false, false);
    }

    private UUID newJourney() {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO " + TestTenants.schema(SANDBOX) + ".journey (id, state, step, created_at, last_activity) "
                        + "VALUES (:id, 'in_progress', 'started', now(), now())")
                .param("id", id)
                .update();
        return id;
    }

    /** Stores the plaintext as is and records, for each call, whether a transaction was active. */
    private static final class RecordingCipher implements PersonalDataCipher {

        private final List<Boolean> calledInTransaction = new CopyOnWriteArrayList<>();

        @Override
        public byte[] encrypt(byte[] plaintext, byte[] context) {
            calledInTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            return plaintext;
        }

        @Override
        public byte[] decrypt(byte[] sealed, byte[] context) {
            calledInTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            return sealed;
        }
    }
}
