#!/usr/bin/env bash
set -euo pipefail

for variable in CONTAINER_IMAGE CONTAINER_NAME DAST_DB_HOST DAST_DB_PORT \
  DAST_DB_NAME DAST_DB_USERNAME DAST_DB_PASSWORD; do
  if [[ -z "${!variable:-}" ]]; then
    echo "::error::Missing required DAST variable: ${variable}"
    exit 1
  fi
done

export PGPASSWORD="${DAST_DB_PASSWORD}"
psql_dast() {
  psql -h "${DAST_DB_HOST}" -p "${DAST_DB_PORT}" -U "${DAST_DB_USERNAME}" -d "${DAST_DB_NAME}" -v ON_ERROR_STOP=1 "$@"
}

# The platform's part, as EUD-380 leaves the database (and as src/test/resources/db/tenant-registry.sql does): the
# pool user, the Flyway user and the role of every tenant of the registry. DAST_DB_USERNAME is the database's
# superuser; the service never connects as it (EUD-381).
app_password="$(openssl rand -hex 24)"
flyway_password="$(openssl rand -hex 24)"
psql_dast -v app_password="${app_password}" -v flyway_password="${flyway_password}" <<'SQL'
CREATE ROLE eudistack_flyway_user LOGIN NOBYPASSRLS NOCREATEROLE PASSWORD :'flyway_password';
CREATE ROLE eudistack_app_user LOGIN NOINHERIT NOBYPASSRLS NOCREATEROLE PASSWORD :'app_password';
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO eudistack_app_user, eudistack_flyway_user;
GRANT SELECT ON public.tenant_registry TO eudistack_app_user, eudistack_flyway_user;
DO $$
DECLARE
    t      record;
    v_role text;
BEGIN
    EXECUTE format('GRANT CREATE ON DATABASE %I TO eudistack_flyway_user', current_database());
    FOR t IN SELECT schema_name FROM public.tenant_registry ORDER BY schema_name LOOP
        v_role := 'role_tenant_' || t.schema_name;
        EXECUTE format('CREATE ROLE %I NOLOGIN', v_role);
        EXECUTE format('GRANT %I TO eudistack_app_user WITH INHERIT FALSE, SET TRUE', v_role);
        EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', v_role);
    END LOOP;
END
$$;
SQL

# Same settings as local-env/compose.yaml in eudistack-platform-dev: local crypto and mail, one proxy in front.
# No machine credential (EUD-277): a confirmation answers 503 and no Verifier or Issuer is ever called.
docker run -d --name "${CONTAINER_NAME}" \
  --network host \
  -e SERVER_PORT=8080 \
  -e DB_URL="jdbc:postgresql://${DAST_DB_HOST}:${DAST_DB_PORT}/${DAST_DB_NAME}" \
  -e DB_USERNAME=eudistack_app_user \
  -e DB_PASSWORD="${app_password}" \
  -e SPRING_FLYWAY_USER=eudistack_flyway_user \
  -e SPRING_FLYWAY_PASSWORD="${flyway_password}" \
  -e PORTAL_ENV=test \
  -e PORTAL_CRYPTO_PROVIDER=local \
  -e PORTAL_LOCAL_DATA_KEY="$(openssl rand -base64 32)" \
  -e PORTAL_HOLDER_REF_KEY="$(openssl rand -base64 32)" \
  -e PORTAL_MAIL_PROVIDER=local \
  -e PORTAL_TRUSTED_PROXIES=1 \
  -e PORTAL_SYSTEM_TOKEN_PROVIDER=file \
  -e PORTAL_SYSTEM_TOKEN_DIRECTORY=/nonexistent/machine-credentials \
  -e PORTAL_VERIFIER_INTERNAL_URL=http://localhost:1/verifier \
  -e PORTAL_ISSUER_INTERNAL_URL=http://localhost:1/issuer \
  -e PORTAL_PUBLIC_HOST_TEMPLATE='{tenant}.localhost' \
  "${CONTAINER_IMAGE}"

# The service migrates the sandbox schema at startup with the Flyway user; its portal configuration is loaded at
# tenant creation, never by a migration, so it is loaded here once the table exists.
config_file="$(dirname "${BASH_SOURCE[0]}")/portal-config-sandbox.json"
for _ in $(seq 1 60); do
  if [[ "$(psql_dast -tAc "SELECT to_regclass('sandbox_issuance_portal.portal_config') IS NOT NULL")" == "t" ]]; then
    psql_dast -v config="$(cat "${config_file}")" <<'SQL'
INSERT INTO sandbox_issuance_portal.portal_config (tenant, config)
VALUES ('sandbox', :'config'::jsonb)
ON CONFLICT (tenant) DO NOTHING;
SQL
    exit 0
  fi
  sleep 2
done
echo "::error::sandbox_issuance_portal.portal_config was not created within 120 s"
docker logs "${CONTAINER_NAME}"
exit 1
