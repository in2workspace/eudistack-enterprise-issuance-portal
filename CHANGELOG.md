# Changelog

All notable changes to this project are documented in this file.
The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and the project
adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.4.0] - 2026-12-07

### Changed

- **EUD-381 — tenancy por rol de PostgreSQL con el SDK de plataforma** (`eudistack-sdk-bom` 0.3.0, `eudistack-tenancy-web-starter`):
  - El tenant lo resuelve el filtro del SDK (cabecera `X-Tenant` o primera etiqueta del host) antes de Spring Security. Cada transacción de negocio asume `role_tenant_<slug>` y el `search_path` de `<slug>_issuance_portal`, y la conexión vuelve al pool como `eudistack_app_user`. El SQL de `journey`, `journey_session`, `journey_issuance`, `portal_config` y `shedlock` ya no lleva esquema.
  - El pool se conecta como `eudistack_app_user` (`DB_USERNAME`/`DB_PASSWORD`). `DB_USERNAME` ya no tiene valor por defecto (antes `admin`): sin ella el servicio arranca, pero el pool no puede conectar y cada petición responde 503; nunca entra como un usuario con privilegios. `DB_URL` no debe llevar `user=` ni `password=`, porque mandarían sobre `DB_USERNAME` y `DB_PASSWORD`. Las migraciones de cada tenant activo las aplica al arrancar el migrador del SDK con `eudistack_flyway_user` (`SPRING_FLYWAY_URL`, `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD`, obligatorias), que además otorga el esquema al rol del tenant. Si falta el rol de un tenant activo o no está concedido a `eudistack_app_user`, el servicio no arranca.
  - Las lecturas y escrituras que se hacían fuera de transacción (configuración del portal, sesión y procesos de emisión) van ahora dentro de una; la configuración, en una transacción de solo lectura. El cifrado y el descifrado de la sesión (KMS) quedan fuera de esa transacción. Un tenant sin esquema todavía no tiene configuración, ni del portal ni de la fuente auténtica, cuando la lectura va en su propia transacción; dentro de la transacción del llamante, el error se propaga.
  - Un tenant desconocido o inactivo responde con el `404 application/problem+json` del SDK, y un registro de tenants ilegible con su `503`. Un `X-Tenant` en mayúsculas responde 400: el SDK no lo pasa a minúsculas.
  - `JourneyExpiryJob` recorre los tenants `active` e `inactive` de `public.tenant_registry` (antes, los esquemas `*_issuance_portal` de `information_schema`). Cada tenant se barre con su rol y su bloqueo de ShedLock, y el fallo de uno se registra con su `tenantDomain` sin parar el barrido. Un slug del registro que el SDK no acepta también se registra y no para el barrido.
- **EUD-381 — observabilidad del SDK**:
  - Los registros salen con la base Logback del SDK: `tenantDomain`, `tenant` (`platform` sin tenant), `trace_id` y `span_id`, con la máscara de JWT, credenciales, correos y documentos. Desaparecen los campos `tenant.id`, `service.version`, `env`, `error.type` y `error.message`.
  - Trazas, métricas (cada 5 s) y registros se exportan por OTLP gRPC (`OTEL_COLLECTOR_GRPC_URL`), cada señal con su interruptor (`MANAGEMENT_OTLP_TRACING_EXPORT_ENABLED`, `MANAGEMENT_OTLP_METRICS_EXPORT_ENABLED`, `MANAGEMENT_OTLP_LOGGING_EXPORT_ENABLED`). Hay un span por sentencia SQL con `db.query.text` sin valores ligados.
  - `http.server.requests` lleva la dimensión `tenant` en lugar de `tenant.id`.

### Removed

- **EUD-381** — filtro de tenant, migrador de esquemas y creación del esquema en la primera petición propios del portal: el esquema de un tenant activado con el servicio en marcha se migra en el siguiente arranque.
- **EUD-381** — exportador OTLP HTTP (`OTEL_EXPORTER_OTLP_ENDPOINT`, puerto 4318), `OTEL_TRACES_EXPORT_ENABLED` y `OTEL_TRACES_SAMPLER_ARG` (el muestreo es `OTEL_SAMPLING_PROBABILITY`), y las dependencias de observabilidad que ahora trae el SDK.

### Added

- **EUD-381** — tests de arquitectura: el portal no depende de WebFlux ni de R2DBC, ni declara filtro de tenant, decorador de `DataSource`, `ObservationConvention` de petición, exportador OTLP o salida de registros propios. `check` falla si el classpath de ejecución trae WebFlux, Reactor Netty o R2DBC.
- **EUD-381** — suite de aislamiento con Testcontainers: permiso denegado fuera de transacción y entre tenants, usuario del pool tras COMMIT y ROLLBACK, peticiones concurrentes, conexiones constantes con 2 y con 10 tenants, propiedad de los esquemas del usuario de Flyway, arranque sin credenciales de Flyway, y el barrido por tenant.

### Deployment

- **EUD-381** — con la auditoría encendida, `public.audit_outbox` y su índice deben existir antes del arranque: `eudistack_app_user` no puede crearlos. Hacen falta `INSERT` sobre la tabla para cada `role_tenant_<slug>` y `SELECT, UPDATE, DELETE` para `eudistack_app_user`.

## [0.3.0] - 2026-12-02

### Added

- **EUD-382 — auditoría en la bandeja de salida** con `auditoria-spring-boot-starter` 0.1.0, apagada por defecto (`AUDIT_PUBLISHER_ENABLED` y `AUDIT_DISPATCHER_ENABLED`). Con el publicador encendido, el recorrido, la fuente auténtica y las incidencias dejan sus eventos en `public.audit_outbox`, con los tipos de la categoría `issuance_portal` del catálogo 2.5.0. Una comprobación del código rechazada por el límite por IP (EUD-375) no tiene recorrido: el recurso de su evento es `email-verification:<id>`.
- **EUD-382 — token de la API de auditoría**: con el dispatcher encendido, el portal lo pide al Verifier con su atestación de auditoría (`AUDIT_M2M_*`) y no arranca si falta alguna variable.
- **EUD-382 — compilación con y sin la librería privada** (DT-002, AD-12): el código que usa el starter está en `src/audit` y sus tests en `src/auditTest`. Se incluye con `-PenableAudit=true` o, sin indicarlo, cuando hay token de GitHub Packages; entonces `build` ejecuta también `auditTest` y comprueba que el JAR lleva el starter y los adaptadores. Sin credenciales, el servicio compila y arranca sin auditar. `ENABLE_AUDIT` hace lo mismo en el `Dockerfile`, y el workflow `pr` compila además sin la librería.
- **EUD-382 — `auditoria.required` (`AUDIT_REQUIRED`)**: con `true`, el servicio no arranca si el publicador está apagado. Tampoco arranca con el publicador encendido en un build sin la librería.

- **EUD-375 — límite de comprobaciones del código del correo**:
  - `POST /journey/email-verification/code` admite como mucho 20 comprobaciones por IP y hora, contadas antes de mirar el código o el recorrido (también un código mal formado o sin código pendiente), y 10 por recorrido y hora, contadas tras confirmar que hay un código pendiente y antes de compararlo. Por encima, 429 `too_many_requests` con `Retry-After` (de 1 a 3600 s) hasta que la comprobación más antigua de la ventana cumple la hora, sin gastar intentos del código.
  - El límite por recorrido vive en la sección cifrada `email_verification` (campo `checks`, vacío si falta: sin migración), es exacto entre instancias y no se reinicia con un código nuevo. Cuentan todas las comprobaciones, también las que responden `invalid_code`, `expired_code` o `too_many_attempts`. El límite por IP es en memoria, por instancia, y es independiente del de envíos.
  - Nueva traza `EMAIL_CODE_CHECKED` `result=too_many_requests`, sin el correo ni el código; con el límite por IP no lleva el recorrido.

- **EUD-359 — varias solicitudes por recorrido, datos no correctos y atestación guardada**:
  - Fuente auténtica con la identidad completa (nombre, apellidos, identificador y su tipo; el pasaporte va como `personal_id`) y la lista de solicitudes de la fuente, cada una con su estado: `available`, `identifier_mismatch`, `identity_mismatch` o `under_review`. `POST /entitlement` responde el contrato 2: `confirmed` o `not_confirmed` (`not_found`, `no_requests` o sin motivo con la lista) y las solicitudes con un `id` opaco y estable en el recorrido (`r1`, `r2`…).
  - Un tipo de identificador que la fuente no acepta da `not_found` sin consultarla y retira el recorrido.
  - Adaptador HTTP de solicitudes configurable por tenant (`url`, `auth` `system_token` o `secret` en SSM, `timeout_seconds`, `identifier_types`, `mapping` y `contract` con nombres y equivalencias), solo HTTPS y sin redirecciones; los valores de la fuente se usan sin traducir. Simulado con varias solicitudes por persona (`settings.people`).
  - `POST /entitlement/requests/{id}/dispute`: el titular dice que los datos de una solicitud no son correctos; se avisa a la fuente si lo admite y la solicitud queda `under_review` aunque la fuente no lo reciba (204).
  - Recorrido con varias solicitudes: tabla `journey_issuance` (una fila por solicitud con proceso) y `journey.completed_at` (migración V6). `POST /journey/confirmation` con `request_id`, con una clave de idempotencia y un proceso de emisión por solicitud. El recorrido se completa con la primera oferta y sigue activo hasta que el titular termina o caduca.
  - `POST /journey/offers` con `request_id`: oferta nueva del proceso de esa solicitud, contra la renovación del Issuer (`POST /api/v1/issuances/{id}/credential-offer`), y otro ticket de alta. Si el Issuer responde que ya no se puede renovar, la solicitud queda guardada y responde 409 `request_saved`.
  - `POST /journey/requests/{request_id}/saved`: el titular declara guardada la atestación de una solicitud (204), sin llamar al Issuer.
  - `GET /journey` del contrato 5: `known_email` y las solicitudes con su estado (`available`, `in_offer`, `saved`, `not_available`), su organización, su identificador, su vista y su oferta.
  - Trazas con la solicitud por su id opaco, recuentos por estado, resultado del aviso, renovación y solicitud guardada con su origen; sin datos personales.
  - El aviso de datos no correctos funciona también en un recorrido completado y activo, tras guardar otra solicitud. Una solicitud ya guardada responde 409 `request_not_available` sin avisar a la fuente, y una solicitud en revisión con proceso ya no obtiene ofertas nuevas (409 `step_not_allowed`).
  - La `url` de una fuente HTTP se valida al cargar la configuración: `https`, con host y sin credenciales, parámetros ni fragmento; si no, `config_unavailable`. Una credencial `secret_ref` solo se lee de SSM bajo el prefijo del propio tenant (`PORTAL_AUTHENTIC_SOURCE_SECRET_TEMPLATE`, con `{tenant}`); sin la plantilla, ninguna fuente puede autenticarse con secreto.
  - Pruebas de rendimiento (p95 < 300 ms) de la comprobación, la oferta nueva, la declaración de guardada y el aviso, además de la confirmación.

- **EUD-314 — el recorrido con el Access Token del Verifier**:
  - Servidor de recursos OAuth 2.0: cada llamada del recorrido exige un Access Token del Verifier del tenant, validado con su JWKS (leído por la red interna, en caché 10 minutos y recargado ante un `kid` desconocido; solo ES256). Comprueba `iss`, `aud` con `portal_client_id`, `exp` e `iat` (obligatorias) y `nbf` con 30 s de margen, `tenant` y `acr` del nivel del tenant o superior, y que sea un Access Token y no un ID Token (exige `jti`; rechaza `nonce` y `auth_time`).
  - Un token que no vale responde 401 `unauthenticated` con `WWW-Authenticate: Bearer`; un `kid` desconocido dentro de la ventana de recarga del JWKS, 401; sin JWKS ni nada en caché, 503 `service_unavailable`; un token válido en un tenant sin `portal_client_id`, 503 `config_unavailable` (el token se valida antes de leer la configuración). El `jwks_uri` del descubrimiento solo aporta su camino, que debe empezar por `/`; el host es siempre el interno.
  - Tipo de identificador según el método de login: certificado (`amr` `hwk` o `swk`) da `personal_id`; una atestación, el que asigna `identifier_types` de `portal_config`.
  - El recorrido se liga al titular por `holder_ref`, un HMAC-SHA256 de `iss` y `sub` con la clave `PORTAL_HOLDER_REF_KEY` (obligatoria). La migración V5 lo añade a `journey_session` y la busca por `journey_id`.
  - `POST /journey` devuelve el recorrido activo del titular (200) sin reescribir la identidad, o abre uno nuevo (201) con la identidad del token. Sin nombre, apellidos o identificador personal en el token, 401. `identification_method` guarda `certificate` o `attestation`.
  - `GET /config`, `POST /incidents`, `/health` y las métricas siguen sin token.
  - Nivel de garantía por tenant: `assurance_level` en `portal_config`, `high` (por defecto) o `substantial`. Con `substantial` se aceptan tokens de nivel sustancial o alto. `GET /config` lo sirve siempre resuelto. Un valor desconocido hace la configuración no válida (`config_unavailable`).
  - Scope de la atestación de login por tenant: `login_attestation_scope` en `portal_config`, opcional (un único scope OAuth, por ejemplo `doctorid`). `GET /config` lo sirve si existe, para que la interfaz lo pida al Verifier y este ofrezca la cartera. Un valor con espacios o caracteres no válidos hace la configuración no válida (`config_unavailable`).

- **EUD-358 — verificación del correo del titular con un código**:
  - `POST /journey/email-verification` envía al correo un código de 6 dígitos (10 minutos de validez y 5 intentos). Un código nuevo anula el anterior y deja de dar por verificado el correo anterior.
  - Límites: 3 envíos por recorrido, 180 s entre envíos (429 `resend_too_soon` con `Retry-After`) y 10 por IP y hora (429 `too_many_requests`). Con 3 envíos, 429 `too_many_codes`.
  - Un envío que no sale responde 503 `email_unavailable`, no se guarda y no cuenta en los límites.
  - `POST /journey/email-verification/code` comprueba el código (400 `invalid_code`, `expired_code` o `too_many_attempts`) y, si es correcto, fija el correo verificado y pasa al paso `email_verified`.
  - Correo por SMTP en español o inglés según `Accept-Language`, con el nombre del portal de `texts.<idioma>.portal.app_name` y sin enlaces. Es la plantilla del correo OTP del wallet (HTML con la marca del tenant, sin ningún enlace ni fuente externa: no carga Google Fonts) con el texto plano como alternativa (`multipart/alternative`). El logo y el fondo de cabecera salen solo si el bloque del tenant en `email-branding.yaml` los activa, desde `EMAIL_ASSETS_BASE_URL/<tenant>/email/`; `EMAIL_BRANDING_PATH` sustituye el fichero, como en el wallet. Con `smtp`, `EMAIL_ASSETS_BASE_URL` es obligatoria. El adaptador local no envía ni registra el código.
  - El código se guarda como SHA-256 del recorrido y el código, en la sección cifrada nueva `email_verification`. La migración V4 añade su columna y el paso `email_verified`.
  - `GET /journey` devuelve `email_verification`. Nuevas trazas del envío y de la comprobación, sin el correo ni el código.

- **EUD-277 — emisión como sistema: confirmación, token de sistema y ticket de alta (fase 1)**: `POST /journey/confirmation` bajo `/issuance-portal/api/v1`. Solo lee `email` (obligatorio y validado: 400 `email_required` o `email_invalid`); exige la identidad y el derecho confirmado (409 `step_not_allowed`) y la configuración del tenant (503 `config_unavailable`). Arma el `payload` con `data_placement` desde la identidad y la fuente, pide la emisión con `delivery` `ui` y `grant_type` `authorization_code`, y responde 200 con `credential_offer_uri`, `expires_at` y, con alta con ticket, `onboarding_url` y `onboarding_expires_at`. El recorrido queda `completed` en `offer_obtained`, con un único `issuance_process_id`, que se guarda con su propio `UPDATE` condicionado (`recordIssuanceProcess`): el `update` genérico del recorrido ya no lo escribe, así que una lectura anterior sin bloqueo no puede borrarlo.
- Una clave de idempotencia por recorrido, generada en la primera confirmación: todos los reintentos, también los que pide la interfaz tras un error, la reutilizan. Desde EUD-358 se guarda con el correo verificado con el que se creó y se cambia por una nueva si el titular verifica otro correo antes de que exista el proceso de emisión. La fila del recorrido se bloquea (`SELECT ... FOR UPDATE`) solo para guardar la clave y para guardar el proceso; la llamada al Issuer va fuera de la transacción. Migración `V3`: `journey.issuance_process_id` sustituye a `issuance_process_ids`.
- Token de sistema por tenant (design 1.4.0, AD-5): la LEARCredentialMachine del portal y su clave se leen de SSM Parameter Store (`ssm`) o de un fichero montado (`file`); la presentación y la `client_assertion` se arman con `eudistack-verifier-client-java`, que rechaza una clave que no corresponde al `cnf`. El token se pide al Verifier por la red interna con `X-Tenant`, `X-Forwarded-Host` del tenant y `X-Forwarded-Proto: https`, se reutiliza hasta 30 s antes de caducar y un 401 del Wallet Unit Service lo invalida.
- Cliente de la API de emisión: el token de sistema, nunca el del titular; hasta 3 reintentos con la misma clave ante error de red y, si se activa `PORTAL_ISSUANCE_RETRY_ON_503`, ante 503, respetando `Retry-After` hasta 10 s (o 1, 2 y 4 s), con 10 s por llamada. Un 4xx o una respuesta sin `Location` o sin oferta da 502 `issuance_rejected`; sin token o sin respuesta, 503 `issuance_unavailable`. La oferta caduca a los 10 minutos de la respuesta.
- Resiliencia del cliente de la API de emisión (SEC-25, SEC-27): esperas de reintento exponenciales con variación aleatoria de hasta un 50 %, y por tenant un `Bulkhead` que limita las emisiones en curso y un cortacircuitos que se abre con errores de red, tiempos agotados y 5xx (nunca con un 4xx). Con cualquiera de los dos activo se responde 503 `issuance_unavailable` sin llamar al Issuer. Propiedades nuevas bajo `issuance-portal.issuance-api`: `max-concurrent-per-tenant` (`PORTAL_ISSUANCE_MAX_CONCURRENT_PER_TENANT`, 20), `circuit-failure-rate-percent` (50), `circuit-minimum-calls` (10) y `circuit-wait-in-open-state` (30 s).
- Ticket de alta en el Wallet Unit Service (`POST {wallet_unit_service_url}/onboarding-tickets`) cuando el tenant tiene `onboarding.enabled`, con `expiresIn` igual a lo que le queda a la oferta menos 60 s, 5 s de espera y sin reintentos. Si falla, 503 `onboarding_unavailable` sin oferta: se guarda el proceso y el recorrido sigue en `entitlement_confirmed`. En esta fase, una confirmación con el proceso ya guardado responde 503 `onboarding_unavailable` sin volver a emitir.
- Traza de la petición de emisión (`issued`, `rejected`, `unavailable`, `system_token_unavailable`, `onboarding_failed`, con el proceso cuando lo hay) y del ticket (`created`, `failed`), sin datos personales, ofertas, direcciones ni tokens.
- `GET /journey` devuelve `attestation` (la vista previa que guardó la fuente auténtica: `type_name`, `fields`, `email` y `email_required`) y `offer` (`credential_offer_uri`, `expires_at` y, con alta con ticket, `onboarding_url` y `onboarding_expires_at`), como dice el contrato. La oferta se devuelve aunque haya caducado. En un tenant con alta con ticket, una oferta sin dirección de alta no se devuelve. Una sección que no se puede leer se omite con un aviso en el log, sin datos personales. `POST /journey` y `POST /journey/withdrawal` no cambian (ampliación de EUD-277, decisión 8).
- Configuración nueva: `PORTAL_SYSTEM_TOKEN_PROVIDER`, `PORTAL_SYSTEM_TOKEN_PARAMETER_TEMPLATE`, `PORTAL_SYSTEM_TOKEN_DIRECTORY`, `PORTAL_VERIFIER_INTERNAL_URL`, `PORTAL_ISSUER_INTERNAL_URL`, `PORTAL_PUBLIC_HOST_TEMPLATE` y `PORTAL_ISSUANCE_RETRY_ON_503`. Sin las obligatorias el servicio no arranca.

- **EUD-281 — módulo de fuente auténtica con adaptador simulado**: `POST /entitlement` bajo `/issuance-portal/api/v1`, sin cuerpo: cualquier dato que envíe la interfaz se ignora. Toma el identificador personal y su tipo (`dni` o `colegiado`) solo de la identidad del recorrido y busca en la fuente siempre por ese tipo. Responde `confirmed` con la vista previa del paso Datos, o `not_confirmed` con el motivo (`not_found`, `not_entitled` o `identifier_mismatch`).
- Contratos publicados en `session.api` para las secciones `identity` (nombre, apellidos, identificador personal con su tipo y correo opcional del Access Token) y `entitlement` (resultado confirmado, tipo de identificador, datos de la atestación, vista previa y momento), con su forma JSON. Un contenido no válido nombra el campo, nunca su valor.
- Reglas de la comprobación: sin fuente para el tipo de atestación, `confirmed` solo con la identidad; persona no encontrada, `not_found`; identificador del tipo buscado distinto o ausente, `identifier_mismatch` (sin distinguir mayúsculas ni espacios); sin derecho, `not_entitled`. Con `not_confirmed` el recorrido se retira con `not_entitled` y sus datos se borran. Con `confirmed`, la sección `entitlement` y el paso `entitlement_confirmed` se guardan en la misma transacción.
- La fuente se consulta en un hilo virtual, sin transacción abierta y con una espera máxima de 10 s. Si falla, no responde o tarda, 503 `authentic_source_unavailable` con `Retry-After: 30`, y el recorrido sigue en curso.
- Sección `authentic_source` de `portal_config`, una entrada por tipo de atestación: adaptador, dirección, referencia al secreto, espera (1 a 10 s), tipos de identificador por los que busca, traducción de atributos a claims con su etiqueta y ajustes del adaptador. Antes de consultar se comprueba que el adaptador existe en el entorno, que admite esos tipos y que cubren los que puede dar el login del tenant. Si no, 503 `config_unavailable`.
- Registro de adaptadores por nombre, adaptado de `eudistack-enterprise-backend`. Un nombre repetido impide arrancar. Con `PORTAL_ENV=pro` el adaptador simulado no se registra.
- Adaptador `simulated` con registros sintéticos en la configuración del tenant. Cada registro se encuentra por DNI o NIE y por número de colegiado, y puede tener un retardo o un fallo forzado.
- Traza de cada comprobación (`audit.authentic_source`: recorrido, tenant, tipo de atestación, adaptador, tipo de identificador, resultado, motivo, duración y momento), sin identificador personal ni datos de la fuente.
- `JourneyAccess.requireInProgress`: un recorrido completado responde 410 `journey_closed` antes de consultar la fuente.

### Changed

- **EUD-382 — la auditoría deja de escribirse en el log**: se retiran los adaptadores de los loggers `audit.journey`, `audit.authentic_source` y `audit.incident`. Con el publicador encendido los eventos van a la bandeja, y un fallo al guardar el evento de un cambio deshace la operación; apagado, no se registra auditoría y el arranque lo avisa en el log.
- **EUD-382 — una petición de emisión por proceso**: de dos confirmaciones simultáneas de la misma solicitud, solo la que registra el proceso deja `PortalIssuanceRequested`.
- **EUD-382 — credenciales**: el build con auditoría descarga el starter con permisos de lectura de GitHub Packages (`GITHUB_ACTOR` y `GITHUB_TOKEN`).

- **EUD-359**: el código del correo solo se puede pedir antes de la primera confirmación, y sirve para todas las solicitudes. `SystemTokenProvider` pasa a `shared.systemtoken`. Las secciones `entitlement` e `issuance` cambian de forma: los recorridos en curso durante el despliegue acaban en `step_not_allowed`. `journey_closed` queda para los recorridos terminados.

- **EUD-314**: el tipo de identificador `dni` pasa a `personal_id` (DNI, NIE o pasaporte), también en `identifier_types` de `authentic_source` y en los registros del adaptador simulado.
- **EUD-314**: sin recorrido activo del titular, todas las llamadas del recorrido responden 410 `journey_closed`; `POST /entitlement` respondía 409 `step_not_allowed`.

- **EUD-358**: `POST /journey/confirmation` ya no lee el cuerpo. Usa el correo verificado del recorrido y, sin él, responde 409 `step_not_allowed`. La emisión y el ticket de alta llevan siempre ese correo, y desaparecen `email_required` y `email_invalid` de la confirmación.
- **EUD-358**: el límite por IP de las incidencias (5 por hora) es ahora una instancia configurable, separada de la del límite de los códigos del correo (10 por hora): cada una tiene su propio presupuesto.
- **EUD-358**: la confirmación exige la sección `email_verification` verificada y con el mismo correo que la sección `email`; una sección `email` sola, sin verificar o con otro correo da 409 `step_not_allowed` y no emite. La migración V4 vacía los correos que había en `journey_session.email`, porque ninguno estaba verificado.
- **EUD-358**: la clave de idempotencia de la emisión se guarda con el correo verificado. Si el titular verifica otro correo antes de que exista el proceso de emisión, la confirmación genera una clave nueva para ese correo (también si el registro es anterior y no guarda el correo). Con el proceso ya creado se mantienen la clave y el proceso (hasta EUD-295 esa confirmación responde 503 `onboarding_unavailable` sin volver a emitir).
- **EUD-358**: el correo (el código de verificación y las incidencias) se envía por el SMTP de SES con `spring.mail`, con las mismas variables `SMTP_*` que el wallet (`SMTP_HOST`, `SMTP_PORT`, `SMTP_USERNAME`, `SMTP_PASSWORD`, `SMTP_FROM`, `SMTP_AUTH`, `SMTP_STARTTLS`, `SMTP_SSL_ENABLE` y los tiempos `SMTP_*_TIMEOUT_MS`, 5 s por defecto). `PORTAL_MAIL_PROVIDER` pasa a valer `smtp` o `local` (sigue siendo obligatoria). Desaparecen el adaptador de la API de SES, la dependencia `sesv2` y `PORTAL_MAIL_FROM`: el remitente es `SMTP_FROM`. `SMTP_FROM` es obligatoria con `smtp` (sin ella el servicio no arranca). El portal exige STARTTLS (`starttls.required`) y valida el certificado del servidor con el truststore del JDK (`ssl.checkserveridentity`): sin TLS no se envían ni las credenciales ni el correo, y `SMTP_SSL_TRUST` no se usa. La comprobación de salud del correo de Spring Boot queda desactivada. Al arrancar con `smtp` se comprueba la sesión de correo efectiva (venga de donde venga): STARTTLS (o TLS implícito) obligatorio, `checkserveridentity` activo, sin `ssl.trust` ni fábricas de sockets propias y protocolo `smtp`; si falla, el servicio no arranca. El fichero de `EMAIL_BRANDING_PATH` ya no se importa como configuración de Spring: se lee aparte y solo se enlaza `email-branding.tenants`, así que no puede fijar ninguna otra propiedad (`spring.mail`, `management`...); un fichero ilegible hace fallar el arranque. `EMAIL_ASSETS_BASE_URL` debe ser una URL `https` absoluta con host. Se excluye la autoconfiguración de Thymeleaf (sin `ThymeleafViewResolver`), las plantillas pasan a `mail-templates/` y el log de `org.thymeleaf.TemplateEngine` queda apagado.

- Health y métricas en la raíz del servicio, como en el resto de servicios de la plataforma (`management.endpoints.web.base-path: /`): `/issuance-portal/health`, `/issuance-portal/health/liveness`, `/issuance-portal/health/readiness` y `/issuance-portal/prometheus`, en lugar de `/issuance-portal/actuator/...`. Los filtros de la cabecera `X-Requested-With` y del tenant dejan pasar solo esas rutas.

### Removed

- **EUD-359**: el formato `records` del adaptador simulado (sustituido por `people`), los motivos `not_entitled` e `identifier_mismatch` de `POST /entitlement` y la regla de un solo proceso de emisión por recorrido. `journey.issuance_process_id` deja de escribirse.

- **EUD-314**: la cookie `journey_session`, el filtro de `X-Requested-With` con su 403 `request_not_allowed` y `SessionId`. Los recorridos abiertos con la cookie quedan sin titular y caducan solos.

### Fixed

Revisión de la orden:

- El adaptador simulado solo se registra con `PORTAL_ENV` `local`, `test`, `dev` o `stg` (DEV usa `dev` en la IaC). Con cualquier otro valor (`pro`, `PRO`, `prod`, vacío…) queda fuera, aunque un tenant lo configure.
- Si el tipo de identificador de la identidad no está entre los que admite la fuente del tenant, 503 `config_unavailable` sin consultarla. El adaptador simulado comprueba que la entrada del tenant sigue eligiéndolo.
- Como mucho 100 búsquedas en la fuente a la vez por instancia (`PORTAL_AUTHENTIC_SOURCE_MAX_LOOKUPS`) y 20 por tenant (`PORTAL_AUTHENTIC_SOURCE_MAX_LOOKUPS_PER_TENANT`), para que la fuente lenta de un tenant no deje sin búsquedas a los demás. Por encima, 503 `authentic_source_unavailable` sin esperar. Un valor menor que 1 impide arrancar. Una búsqueda cancelada antes de empezar (por la espera máxima o por una petición interrumpida) devuelve su plaza.
- Una entrada de `authentic_source` con una clave distinta de `attestation_type` (por ejemplo, una errata) es una configuración no válida (503 `config_unavailable`, con el campo en el log). Antes dejaba el tipo sin fuente y se confirmaba a cualquier titular. Cada confirmación sin fuente deja un aviso en el log con el tenant y el tipo de atestación.
- Un elemento vacío en la traducción de la configuración (`"mapping": [null]`) es una configuración no válida (503 `config_unavailable`, con el campo en el log), no un error 500.
- La respuesta de `POST /entitlement` y los documentos JSON de la configuración y de las secciones `identity` y `entitlement` no muestran datos personales, direcciones ni secretos en su representación de texto.

## [0.2.0] - 2026-10-27

### Added

- **EUD-276 — configuración del portal e incidencias**: tabla `portal_config` en el esquema de cada tenant (migración `V2`, sin datos), con la configuración del portal en JSON: la parte pública del contrato (`texts`, `legal_links`, `support`, `wallet_url`) y la interna del servicio (tipo de atestación, colocación de datos, alta con ticket, `client_id` del portal y tipo de identificador por tipo de atestación). Se valida al leerla: una configuración incompleta, con `wallet_url` o un enlace legal que no son URL `https`, se trata como ausente.
- `GET /config`, sin token ni cookie, con solo la parte pública. Caché de 5 minutos por tenant (`issuance-portal.portal-config.cache-ttl`) que no guarda la ausencia ni la configuración no válida. Sin configuración válida, o si el tenant aún no tiene tabla, responde 503 `config_unavailable`.
- `POST /incidents`, sin token ni cookie: valida los campos del contrato (400 `bad_request`, con solo los nombres de los campos en `detail`), envía la incidencia en texto plano a `support.email` del tenant con el correo del titular en `Reply-To` y responde 202 con `response_time`. No guarda la incidencia. Sin dirección de soporte o plazo, o si el envío falla, 503 `service_unavailable`.
- Envío por Amazon SES (`PORTAL_MAIL_PROVIDER=ses`) o adaptador local que no envía (`local`), con el remitente en `PORTAL_MAIL_FROM`. Las dos variables son obligatorias.
- Límite de 5 incidencias en cualquier hora por cliente, con una ventana deslizante sobre las últimas incidencias aceptadas (una IPv6 cuenta por su /64), comprobado después de validar el cuerpo; un envío que falla no cuenta. Al superarlo, 429 `too_many_requests` con `Retry-After`, un log `rate.limit.exceeded` (uno por cliente y hora, con su IP: única excepción a «sin datos personales en los logs») y el contador `issuance_portal.incidents.rate_limited` por tenant. El límite es por instancia.
- El correo de la incidencia se limita a 254 caracteres ASCII con un formato estricto, porque va en el `Reply-To`. El asunto y los campos del cuerpo quedan en una sola línea, sin separadores de línea Unicode ni caracteres invisibles de formato.
- Un tenant dado de alta con el servicio en marcha obtiene su esquema en su primera petición, sin reiniciar ni desplegar.
- Traza de cada intento de envío (`audit.incident`: tenant, tipo, resultado y motivo del fallo), sin el contenido de la incidencia.
- La IP del cliente se toma de `X-Forwarded-For` contando los proxies de la plataforma desde la derecha (`PORTAL_TRUSTED_PROXIES`: 1 detrás de nginx, 2 detrás de CloudFront y el ALB, obligatoria), nunca de lo que escribe el cliente; solo se acepta una IP literal, en forma canónica. Se ignora la cabecera `Forwarded`.

## [0.1.0] - 2026-10-19

### Added

- **EUD-275 — servicio, recorrido y sesión**: servicio nuevo en Java 25 y Spring MVC sobre hilos virtuales, con un paquete por módulo (`journey`, `identification`, `authenticsource`) y la sesión compartida (`session`). Las pruebas de arquitectura impiden que un módulo use a otro fuera de su paquete `api`.
- Tenant resuelto a partir del host (o de `X-Tenant` en dominios propios) y comprobado en `public.tenant_registry`; un tenant desconocido responde 404 `tenant_not_found`. Esquema por tenant `<tenant>_issuance_portal`, migrado con Flyway al arrancar.
- `POST /journey`, `GET /journey` y `POST /journey/withdrawal` bajo `/issuance-portal/api/v1`, con la cookie `journey_session` (`HttpOnly`, `Secure`, `SameSite=Lax`, ruta `/issuance-portal`). Empezar un recorrido retira el anterior del navegador; retirar un recorrido completado solo cierra su sesión.
- Sesión del recorrido con una sección por módulo, datos personales cifrados por sobre con AES-256-GCM (clave de datos de KMS o clave local) y solo el hash del identificador de sesión en la base de datos. Puertos publicados para los otros módulos: `JourneyAccess`, `JourneyProgress` y `JourneyWithdrawal`.
- Caducidad por inactividad (15 minutos) en cada petición y en un barrido cada minuto con bloqueo ShedLock por tenant.
- Traza de cada cambio del recorrido sin datos personales, de momento como log estructurado (el envío a la API de auditoría está pendiente).
- Con PostgreSQL caído, todas las rutas responden 503 `service_unavailable` (también desde el filtro de tenant y al abrir la transacción), con un timeout de conexión de 3 s.
- Los filtros de la cabecera `X-Requested-With` y del tenant se aplican a todo salvo `/actuator`, sobre la ruta normalizada.
- Errores como Problem (RFC 9457), cabecera `X-Requested-With: issuance-portal` obligatoria en las peticiones que cambian estado, logs JSON con el contrato de observabilidad, métricas por tenant e imagen Docker con sus pipelines de CI.

### Fixed

Revisión de la PR #1:

- Las cabeceras de seguridad se envían en todas las respuestas, también en los errores.
- Al acceder a un recorrido caducado o retirado, el cierre se guarda en su propia transacción y no se deshace con el 410. Un recorrido anterior ya inactivo se retira como `expired`, no como `cancelled`.
- El barrido lee los candidatos por páginas y retira cada uno en su propia transacción, solo si sigue inactivo; la sesión se borra con la misma condición. Cubre también los tenants desactivados que aún tienen esquema.
- El servicio no arranca con la clave local fuera de `PORTAL_ENV=local` o `test`, ni en ECS. `PORTAL_ENV` es obligatorio.
- Las claves de datos de KMS en caché caducan por tiempo desde que se obtienen, no desde el último uso.
- Las pruebas de arquitectura impiden que el dominio dependa de algo que no sea Java o el propio dominio, y que la aplicación dependa de la infraestructura.
