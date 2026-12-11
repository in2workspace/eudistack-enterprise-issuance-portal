package es.in2.issuanceportal.shared.archfixture;

import org.springframework.jdbc.datasource.DelegatingDataSource;

/** Architecture test fixture: a DataSource decorator of the portal. */
public class OwnDataSource extends DelegatingDataSource {
}
