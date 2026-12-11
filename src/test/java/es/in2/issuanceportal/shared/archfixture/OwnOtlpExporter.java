package es.in2.issuanceportal.shared.archfixture;

import io.micrometer.registry.otlp.OtlpConfig;

/** Architecture test fixture: the portal configuring an OTLP exporter of its own. */
public class OwnOtlpExporter {

    public OtlpConfig config() {
        return OtlpConfig.DEFAULT;
    }
}
