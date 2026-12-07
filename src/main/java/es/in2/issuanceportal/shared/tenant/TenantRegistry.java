package es.in2.issuanceportal.shared.tenant;

import java.util.List;

/**
 * The platform's catalogue of tenants. This service only reads it. Whether a request's tenant is active is checked by
 * the platform SDK's tenant filter; the service only lists tenants for work that has no request, such as expiry.
 */
public interface TenantRegistry {

    /**
     * The tenants whose schema may hold journeys: {@code active} and {@code inactive}. A deactivated tenant still
     * holds the personal data of its open journeys, which must expire too. {@code provisioning} and {@code failed}
     * are left out: their schema may not be migrated yet.
     */
    List<TenantId> tenantsWithJourneys();
}
