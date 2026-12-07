package es.in2.issuanceportal.shared.tenant;

import com.eudistack.tenancy.web.TenantContext;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs each test method inside the context of tenant {@code sandbox}, as a request of that tenant runs: for tests that
 * call the application services of a single tenant directly, without the tenant filter.
 */
public class AsSandbox implements InvocationInterceptor {

    @Override
    public void interceptTestMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> invocationContext,
                                    ExtensionContext extensionContext) throws Throwable {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        TenantContext.runWithTenant("sandbox", () -> {
            try {
                invocation.proceed();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        if (failure.get() != null) {
            throw failure.get();
        }
    }
}
