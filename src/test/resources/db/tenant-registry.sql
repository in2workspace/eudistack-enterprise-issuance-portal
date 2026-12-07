-- Stand-in for the platform-owned database as EUD-380 leaves it (eudistack-platform-dev/local-env/postgres:
-- init-databases.sh and seed-db-roles.sql): the tenant registry, the two platform users and one role per tenant.
CREATE TABLE IF NOT EXISTS public.tenant_registry (
    schema_name   VARCHAR(64)  PRIMARY KEY,
    display_name  VARCHAR(255) NOT NULL,
    tenant_type   VARCHAR(20)  NOT NULL DEFAULT 'simple',
    status        VARCHAR(20)  NOT NULL DEFAULT 'active',
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ  NOT NULL DEFAULT now()
);

INSERT INTO public.tenant_registry (schema_name, display_name, tenant_type, status) VALUES
    ('sandbox', 'EUDIStack Sandbox', 'multi_org', 'active'),
    ('kpmg',    'KPMG',              'simple',    'active'),
    ('retired', 'Retired tenant',    'simple',    'inactive')
ON CONFLICT (schema_name) DO NOTHING;

-- eudistack_app_user: the service's pool. NOINHERIT: it only gets a tenant's privileges through the SDK's
-- SET LOCAL ROLE role_tenant_<slug>. eudistack_flyway_user: migrations; it creates and owns the tenant schemas.
CREATE ROLE eudistack_flyway_user LOGIN NOBYPASSRLS NOCREATEROLE PASSWORD 'flyway';
CREATE ROLE eudistack_app_user LOGIN NOINHERIT NOBYPASSRLS NOCREATEROLE PASSWORD 'app';

REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO eudistack_app_user, eudistack_flyway_user;
GRANT SELECT ON public.tenant_registry TO eudistack_app_user, eudistack_flyway_user;

DO $$
DECLARE
    t       record;
    v_role  text;
BEGIN
    EXECUTE format('GRANT CREATE ON DATABASE %I TO eudistack_flyway_user', current_database());
    -- The tenant onboarding's part: the role of every tenant of the registry, granted to the pool user.
    FOR t IN SELECT schema_name FROM public.tenant_registry ORDER BY schema_name LOOP
        v_role := 'role_tenant_' || t.schema_name;
        EXECUTE format('CREATE ROLE %I NOLOGIN', v_role);
        EXECUTE format('GRANT %I TO eudistack_app_user WITH INHERIT FALSE, SET TRUE', v_role);
        EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', v_role);
    END LOOP;
END
$$;
