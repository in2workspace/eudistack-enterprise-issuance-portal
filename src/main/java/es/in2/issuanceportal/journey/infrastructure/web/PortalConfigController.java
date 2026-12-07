package es.in2.issuanceportal.journey.infrastructure.web;

import com.eudistack.tenancy.TenantContextKeys;
import es.in2.issuanceportal.journey.application.PortalConfigService;
import es.in2.issuanceportal.shared.tenant.TenantId;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/** {@code GET /config} of the contract (annex/openapi.yaml). Public: no token, no session. */
@RestController
class PortalConfigController {

    private final PortalConfigService service;

    PortalConfigController(PortalConfigService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/config")
    PortalConfigResponse config(@RequestAttribute(TenantContextKeys.TENANT) String tenantDomain) {
        return PortalConfigResponse.of(service.current(new TenantId(tenantDomain)));
    }
}
