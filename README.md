# eudistack-enterprise-issuance-portal

Service behind the EUDIStack issuance portal. It runs the holder's journey, identifies the holder and
checks the tenant's authentic source, sharing one server-side journey session between its three
modules: Journey, Identification and Authentic source.

It replaces the demo Node server of `eudistack-enterprise-cert-identifier-service`.

## Stack

Java 25, Spring Boot 3.5, Spring MVC on virtual threads, PostgreSQL (schema per tenant), hexagonal
architecture with one package per module.

## Commands

| Task | Command |
|------|---------|
| Build, test, checkstyle, coverage | `./gradlew build` |
| Tests only | `./gradlew test` |
| Tests of the audit code | `./gradlew auditTest` |
| Build without the audit library | `./gradlew build -PenableAudit=false` |
| Run with the rest of the platform | `make up` in `eudistack-platform-dev` |

## Audit

The audit library (`auditoria-spring-boot-starter`) is private. The code that uses it lives in `src/audit`
and `src/auditTest`, and is built only with the audit enabled: with `-PenableAudit=true`, or, when the
property is not given, when there is a GitHub Packages token (`GITHUB_ACTOR` and `GITHUB_TOKEN`, or
`gpr.user` and `gpr.token`). Without it the service builds and runs, and records no audit trail. It does not
start if it is then asked to audit (`AUDIT_PUBLISHER_ENABLED`) or if auditing is required
(`AUDIT_REQUIRED`). Import the project in the IDE with the audit enabled to see those sources.

The API is served under `/issuance-portal/api/v1`. The functional specification, the design and the
story breakdown live in `eudistack-platform-dev`, under `docs/features/EUD-262-servicio-portal-emision/`.
