package es.in2.issuanceportal.shared.tenant;

import com.eudistack.tenancy.TenantContextKeys;
import com.eudistack.tenancy.web.TenantContext;
import jakarta.servlet.http.HttpServletRequest;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** Tenant helpers for tests: a request already resolved, a tenant's schema, and work inside a tenant's context. */
public final class TestTenants {

    private TestTenants() {
    }

    /** Hands over a request the SDK's tenant filter has already resolved. */
    public static void resolved(HttpServletRequest request, TenantId tenant) {
        request.setAttribute(TenantContextKeys.TENANT, tenant.value());
    }

    /** The tenant's schema of this service, quoted, for the qualified SQL of fixtures. */
    public static String schema(TenantId tenant) {
        return "\"" + schemaName(tenant) + "\"";
    }

    /** The tenant's schema of this service, unquoted. */
    public static String schemaName(TenantId tenant) {
        return tenant.value() + "_issuance_portal";
    }

    /** Runs the work as a request of the tenant would: with the tenant in the SDK's context. */
    public static <T> T as(TenantId tenant, Supplier<T> work) {
        AtomicReference<T> result = new AtomicReference<>();
        TenantContext.runWithTenant(tenant.value(), () -> result.set(work.get()));
        return result.get();
    }

    /** {@link #as(TenantId, Supplier)} for work without a result. */
    public static void as(TenantId tenant, Runnable work) {
        TenantContext.runWithTenant(tenant.value(), work);
    }

    /**
     * The bean as a request of the tenant would call it: each call whose first argument is a {@link TenantId} runs
     * inside that tenant's context, so its transactions assume that tenant's role. Other calls go through as they are.
     */
    public static <T> T scoped(Class<T> type, T target) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> args != null && args.length > 0 && args[0] instanceof TenantId tenant
                        ? invokeAs(tenant, target, method, args)
                        : invoke(target, method, args)));
    }

    private static Object invokeAs(TenantId tenant, Object target, Method method, Object[] args) throws Throwable {
        AtomicReference<Object> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        TenantContext.runWithTenant(tenant.value(), () -> {
            try {
                result.set(invoke(target, method, args));
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        if (failure.get() != null) {
            throw failure.get();
        }
        return result.get();
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
