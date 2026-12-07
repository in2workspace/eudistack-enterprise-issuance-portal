-- Privileges on public.audit_outbox where the audit publisher is on, after the starter's own script has created it
-- as the superuser (design-adopcion-microservicios.md 2.7 §6.1: they belong to the audit order, not to EUD-380).
-- Each tenant role inserts its events in the business transaction, with the role already assumed; the pool user,
-- without tenant, is the dispatcher that claims, marks and deletes them.
SET search_path = pg_catalog, pg_temp;

DO $$
DECLARE
    t record;
BEGIN
    FOR t IN SELECT schema_name FROM public.tenant_registry ORDER BY schema_name LOOP
        EXECUTE format('GRANT INSERT ON public.audit_outbox TO %I', 'role_tenant_' || t.schema_name);
    END LOOP;
END
$$;

GRANT SELECT, UPDATE, DELETE ON public.audit_outbox TO eudistack_app_user;
