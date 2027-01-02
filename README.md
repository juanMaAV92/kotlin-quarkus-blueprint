# Kotlin Quarkus Blueprint

<!-- blueprint:start -->
Plantilla de servicio REST en Kotlin sobre Quarkus, con código bloqueante en hilos virtuales, arquitectura hexagonal y [`kotlin-utils`](https://juanmaav92.github.io/kotlin-utils). Trae un ejemplo de usuarios que recorre transacciones, sagas, eventos, llamadas a otros servicios, logs, trazas y apagado ordenado.

[![CI](https://github.com/juanMaAV92/kotlin-quarkus-blueprint/actions/workflows/ci.yml/badge.svg)](https://github.com/juanMaAV92/kotlin-quarkus-blueprint/actions/workflows/ci.yml)

[Documentación de kotlin-utils](https://juanmaav92.github.io/kotlin-utils) · [Licencia MIT](LICENSE)
<!-- blueprint:end -->
<!-- service: Servicio REST en Kotlin sobre Quarkus, con código bloqueante en hilos virtuales. Describe aquí qué hace. -->
<!-- service:  -->
<!-- service: [Documentación de kotlin-utils](https://juanmaav92.github.io/kotlin-utils) -->

- [Correr en local](#correr-en-local)
- [Cómo viaja una petición](#cómo-viaja-una-petición) y [qué usar para cada cosa](#función-saga-publish-o-notify)
- [Contrato de la API](#contrato-de-la-api) y [configuración](#configuración)
- [Logs y trazas](#logs-y-trazas), [depurar una integración](#depurar-una-integración) y [apagado](#apagado)
- [Pruebas](#pruebas) y [límites conocidos](#límites-conocidos)

## Correr en local

Necesitas un **JDK 25**, **Docker** (la base de datos de desarrollo y de pruebas es un contenedor que Quarkus arranca solo) y un token de GitHub con el permiso `read:packages`, porque `kotlin-utils` se descarga de GitHub Packages.

Versiones: Kotlin 2.4, Quarkus 3.40 LTS, Gradle 9.9 (wrapper incluido), PostgreSQL 16.

```bash
export GITHUB_USERNAME=tu-usuario
export GITHUB_TOKEN=tu-token
./gradlew quarkusDev
```

En otra terminal:

```bash
curl -i -X POST http://localhost:8080/users \
  -H 'Content-Type: application/json' \
  -d '{"name":"Ada","email":"ada@example.com","age":30}'
```

```
HTTP/1.1 201 Created
content-length: <n>
Content-Type: application/json;charset=UTF-8
X-Trace-Id: <id de la traza>

{"id":"<uuid>","name":"Ada","email":"ada@example.com","version":0,"account_id":null}
```

| Método | Ruta | Qué muestra |
|---|---|---|
| `POST` | `/users` | Validación, transacción y `publish`. Email repetido: `409 USER_EMAIL_TAKEN` |
| `GET` | `/users/{id}` | Lectura de solo lectura. No existe: `404 USER_NOT_FOUND` |
| `GET` | `/users?page=1&limit=10` | Paginación con dos consultas |
| `PUT` | `/users/{id}` | Bloqueo optimista con `version` opcional: `409 USER_VERSION_CONFLICT` |
| `POST` | `/users/{id}/account` | `saga`: crea una cuenta en otro servicio y guarda su id |
| `GET` | `/users/{id}/profile` | Dos llamadas externas en paralelo |

Las dos últimas llaman a los servicios de cuentas (`ACCOUNT_URL`) y notificaciones (`NOTIFICATION_URL`, solo el perfil). En local no hay nada escuchando ahí, así que responden `503`, y el correo de bienvenida queda reintentando en segundo plano. Para probarlas, apunta esas variables a un simulador como WireMock.

La especificación OpenAPI está en `/q/openapi`, la salud en `/health`, `/health/live` y `/health/ready`, y `api-collection/` es una colección de [Bruno](https://www.usebruno.com/downloads) con estas peticiones y lo que cada una debe responder.

<!-- blueprint:start -->
## Crea tu propio servicio

```bash
./scripts/new-service.sh billing-api com.acme.billing ../billing-api
cd ../billing-api
git init
./gradlew build
```

El generador copia los archivos que git tiene versionados (haz commit de lo nuevo antes) y cambia el nombre del servicio (aplicación, proyecto de Gradle, imagen y contenedores, base de datos, etiqueta de los logs) y el paquete. No copia la licencia ni el propio generador, y no sobrescribe un destino que ya exista.

- Nombre: minúsculas, números y guiones, hasta 50 caracteres.
- Paquete: dos o más segmentos de minúsculas y números, sin `_` ni palabras reservadas, hasta 40 caracteres.

El servicio nuevo arranca con el ejemplo de usuarios: reemplázalo por tu dominio.

<!-- blueprint:end -->
## Cómo viaja una petición

```mermaid
flowchart LR
    C[Cliente] --> F["Filtros HTTP"]
    F --> R["Controller, en un hilo virtual"]
    R --> U["Caso de uso"]
    U -->|"Transactions"| DB[("PostgreSQL")]
    U -->|"puerto de salida"| A["Cliente REST"]
    DB -.->|"outbox, tras el commit"| O["OutboxRelay"]
    O --> H["EventHandler"]
```

- El controller (`api/`) traduce HTTP a un puerto de entrada. Cada petición corre en un hilo virtual: el código bloquea y ya.
- El caso de uso (`core/`) no conoce Quarkus web, JPA ni `infra/`.
- `Transactions` es la única forma de abrir una transacción. `write` confirma al retornar y deshace con cualquier excepción; `read` es de solo lectura también en la base. Un bloque anidado se une al de fuera.
- Dentro de una transacción no se llama a otros servicios: un filtro lo impide, y `Parallel` tampoco se puede usar ahí.
- Cuando no quedan cupos de base de datos, la petición responde `503 DATABASE_BUSY` enseguida en vez de esperar una conexión.
- Las entidades JPA no salen de `infra/persistence`; se cargan en solo lectura y solo se guarda lo que el adaptador escribe a propósito.
- Los errores salen con un mismo formato; el `ErrorKind` decide el status.

## Función, `saga`, `publish` o `notify`

| Lo que necesitas | Usa | Garantía | Ejemplo |
|---|---|---|---|
| Pasos que caben en tu base de datos | Una función con `tx.write` | Todo o nada | `UpdateUserUseCase` |
| Cambiar algo en otro servicio y en tu base, y responder con el resultado | `saga` | Deshace lo hecho si algo falla, mientras el proceso viva | `LinkAccountUseCase` |
| Que algo pase sí o sí después del commit, sin que el cliente espere | `events.publish` | Se guarda con la transacción y se entrega **al menos una vez** | `CreateUserUseCase` → correo de bienvenida |
| Un aviso que se puede perder (refrescar, limpiar caché) | `events.notify` | En memoria, tras el commit; sin reintentos | Sin uso en el ejemplo |

Los pasos de una `saga` son clases de `core/step/`: `Step` si no hay nada que deshacer, `UndoableStep` si lo hay. Corren en el orden en que el caso de uso los llama.

Un `EventHandler` es un bean: con implementarlo basta. El evento lleva `@EventName`. Un handler de `publish` falla lanzando y el relay lo reintenta (hasta 10 intentos, con espera `2^intento` segundos y máximo 5 minutos). Cada instancia entrega hasta 50 eventos a la vez, y cuando hay muchos los reserva y los guarda por lotes: ese es también el máximo de llamadas simultáneas que recibe el servicio al que llame un handler. Para leer de varios sitios a la vez, `Parallel`, fuera de toda transacción.

## Estructura

```
com.juanmaav.blueprint
├── api/                  # entrada
│   ├── controllers/      #   endpoints REST
│   ├── dto/              #   cuerpos de petición y respuesta
│   ├── exception/        #   errores a respuesta HTTP
│   ├── filters/          #   log de peticiones y X-Trace-Id
│   └── jobs/             #   @Scheduled: outbox y estadísticas
├── core/                 # negocio
│   ├── domain/           #   modelos, reglas, eventos y errores
│   ├── port/input/       #   lo que el servicio ofrece
│   ├── port/output/      #   lo que necesita: repositorio, transacciones, eventos, servicios
│   ├── step/             #   pasos de una saga, uno por clase
│   └── usecase/          #   un caso de uso por operación
└── infra/                # salida y plataforma
    ├── audit/            #   handlers de auditoría
    ├── client/           #   clientes REST y sus adaptadores
    ├── config/           #   logs, trazas, concurrencia y apagado
    ├── events/           #   outbox y entrega de eventos
    └── persistence/      #   JPA y transacciones
```

Fuera de `src/`: `observability/fluent-bit/` (de los contenedores a Loki), `scripts/` (comprobaciones de logs, apagado y carga) y `api-collection/`.

## Contrato de la API

Es el mismo de [go-blueprint](https://github.com/juanMaAV92/go-blueprint): un servicio hecho con uno puede llamar a otro hecho con el otro.

Los campos van en `snake_case`. Todo error tiene la misma forma:

```json
{"code":"USER_VERSION_CONFLICT","messages":["User … was modified by someone else; reload and try again"],"details":{"user_id":"…","expected_version":0,"current_version":2}}
```

`code` es estable y sirve para decidir; `messages` es para personas; `details` solo aparece si hay datos útiles, y nunca trae lo que respondió otro servicio.

| Código | Estado | Cuándo |
|---|---|---|
| `INVALID_REQUEST_BODY` | 400 | El cuerpo no es JSON o un campo tiene otro tipo |
| `VALIDATION_FAILED` | 400 | Falta un campo o no cumple una regla. Trae todos los problemas a la vez. También `page` y `limit` fuera de rango |
| `NOT_FOUND`, `METHOD_NOT_ALLOWED` | 404, 405 | La ruta no existe o no admite ese método |
| `INTERNAL_ERROR` | 500 | La causa queda en el log, nunca en la respuesta |
| `DATABASE_BUSY` | 503 | No hay conexiones libres |
| `<SERVICIO>_SERVICE_TIMEOUT`, `…_UNAVAILABLE` | 504, 503 | Otro servicio no respondió a tiempo, o falló |

Las listas responden `{"data":[…],"meta":{"total":42,"page":1,"limit":10,"last_page":5}}`.

## Configuración

Todo se ajusta con variables de entorno. El resto de propiedades de Quarkus también (`QUARKUS_LOG_LEVEL`, `QUARKUS_OTEL_SDK_DISABLED`).

Perfiles: `dev` (`quarkusDev`; logs legibles, nivel DEBUG, trazas sin exportar), `test` y `prod` (el de la imagen Docker; logs JSON y trazas por OTLP).

### Solo en `prod`

| Variable | Default | Cuándo cambiarla |
|---|---|---|
| `DB_HOST`, `DB_NAME`, `DB_USER`, `DB_PASSWORD` | obligatorias | Siempre |
| `DB_PORT` | `5432` | La base escucha en otro puerto |
| `ENVIRONMENT` | `prod` (`dev` fuera de `prod`) | Para distinguir staging, sandbox… en las trazas |
| `OTEL_TRACE_EXPORTER_ENDPOINT` | `localhost:4317` | Dirección del colector OTLP, como `host:puerto`, sin `http://` |
| `HTTP_IDLE_TIMEOUT` | `60s` | Súbelo por encima del de tu balanceador |
| `QUARKUS_THREAD_POOL_CORE`, `QUARKUS_THREAD_POOL_MAX`, `QUARKUS_THREAD_POOL_QUEUE` | `4` / `32` / `512` | Rara vez: los endpoints corren en hilos virtuales, no en este pool |

La imagen fija además `QUARKUS_PROFILE=prod` y `JAVA_OPTS="-XX:MaxRAMPercentage=50 -XX:+ExitOnOutOfMemoryError"`; cambia `JAVA_OPTS` para dar más o menos memoria a la JVM. `HOSTNAME` (la pone Docker) es el campo `instance` de los logs.

### Base de datos

| Variable | Default | Cuándo cambiarla |
|---|---|---|
| `DB_POOL_MAX_SIZE` | `10` | Más tráfico, si la base admite las conexiones de todas las instancias. Los cupos de transacción son este número menos 1 |
| `DB_ADMISSION_TIMEOUT` | `2S` | Cuánto espera una petición un cupo antes del `503 DATABASE_BUSY` |
| `DB_STATEMENT_TIMEOUT_MS` | `10000` (milisegundos) | Consultas que de verdad necesitan más. PostgreSQL cancela la que lo pase |
| `DB_TRANSACTION_TIMEOUT` | `15S` | Junto con la anterior |
| `DB_ACQUISITION_TIMEOUT` | `3S` | Espera de una conexión del pool por lo que no pasa por los cupos (salud, migraciones) |
| `DB_MIGRATE_AT_START` | `true` | `false` si otro es dueño del esquema |

Mantén siempre **admisión < consulta < transacción** (`2 s < 10 s < 15 s`): así cada límite salta antes que el siguiente y el error dice qué pasó.

Si el servicio convive con otro sobre la misma base: un solo dueño de Flyway, `JOBS_ENABLED=false` donde los jobs no deban correr, y el otro servicio debe incrementar la columna `version` de `users` en cada escritura; si no, sus cambios se pisan sin conflicto.

### Clientes HTTP

Cada cliente tiene su bloque: dirección, dos timeouts y el interruptor de su log.

**Cuentas** (`account`)

| Variable | Default | Cuándo cambiarla |
|---|---|---|
| `ACCOUNT_URL` | `http://localhost:8090` | Siempre fuera de local |
| `ACCOUNT_CONNECT_TIMEOUT_MS` | `2000` | El servicio está lejos o es lento al conectar |
| `ACCOUNT_READ_TIMEOUT_MS` | `5000` | Sus respuestas tardan más. Ojo: vincular una cuenta puede tardar 4 × (conexión + lectura) |
| `HTTP_LOG_CLIENT_ACCOUNT` | `false` | Para [ver sus llamadas](#depurar-una-integración) |

**Notificaciones** (`notification`)

| Variable | Default | Cuándo cambiarla |
|---|---|---|
| `NOTIFICATION_URL` | `http://localhost:8089` | Siempre fuera de local |
| `NOTIFICATION_CONNECT_TIMEOUT_MS` | `2000` | El servicio está lejos o es lento al conectar |
| `NOTIFICATION_READ_TIMEOUT_MS` | `5000` | Sus respuestas tardan más. Con la de conexión debe sumar mucho menos de 60 s (ver [límites](#límites-conocidos)) |
| `HTTP_LOG_CLIENT_NOTIFICATION` | `false` | Para [ver sus llamadas](#depurar-una-integración) |

Para añadir un cliente, con `configKey` = `billing`:

1. En `application.yml`:

   ```yaml
   quarkus:
     rest-client:
       billing:
         url: ${BILLING_URL:http://localhost:8091}
         connect-timeout: ${BILLING_CONNECT_TIMEOUT_MS:2000}
         read-timeout: ${BILLING_READ_TIMEOUT_MS:5000}

   app:
     http-log:
       clients:
         billing:
           enabled: ${HTTP_LOG_CLIENT_BILLING:false}
   ```

   En el bloque `"%test"`, apunta su `url` a `http://localhost:1`.

2. La interfaz, en `infra/client/`, con `@RegisterRestClient(configKey = "billing")`, `@RegisterProvider(DownstreamErrorMapper::class)` y `@RegisterProvider(HttpClientLogFilter::class)`.
3. El puerto en `core/port/output/` y su adaptador en `infra/client/`, como `RestAccounts`: `IdempotentCalls` reintenta lo que se puede repetir y traduce los fallos a `503` o `504`.

### Jobs y eventos

| Variable | Default | Cuándo cambiarla |
|---|---|---|
| `JOBS_ENABLED` | `true` | `false` donde otro servicio o instancia ya corre el job. No afecta al outbox |
| `OUTBOX_RELAY_ENABLED` | `true` | `false` solo si otra instancia con la misma base y los mismos handlers entrega los eventos |

### Logs, trazas y apagado

El log de cada cliente se prende en [su bloque](#clientes-http).

| Variable | Default | Cuándo cambiarla |
|---|---|---|
| `HTTP_LOG_ENABLED` | `true` | `false` si el balanceador ya registra las peticiones entrantes |
| `HTTP_LOG_HEADERS` | `user-agent,content-type` | Necesitas otra cabecera. Las de credenciales no se escriben aunque las pongas, y se oculta la que lleve un secreto en el nombre o en el valor |
| `HTTP_LOG_ERROR_BODY` | `false` | Solo [mientras depuras](#depurar-una-integración) |
| `HTTP_LOG_ERROR_BODY_MAX_BYTES` | `2048` | El cuerpo sale recortado |
| `LOG_ASYNC_ENABLED` | `true` | `false` para escribir en el hilo que registra: más lento, sin cola que perder |
| `LOG_ASYNC_QUEUE_LENGTH` | `1024` | Picos de logs que llenan la cola |
| `LOG_ASYNC_OVERFLOW` | `block` | `discard` prefiere perder líneas a frenar peticiones |
| `OTEL_TRACES_RATIO` | `1.0` | Menos de `1.0` para muestrear con mucho tráfico |
| `SHUTDOWN_TIMEOUT` | `20S` | Peticiones más largas. Sube también el plazo del orquestador ([apagado](#apagado)) |
| `SHUTDOWN_DELAY` | `0S` | El balanceador sigue enviando peticiones tras `SIGTERM`. Se suma al plazo |

### Build, pruebas y recolector

| Variable | Default | Cuándo cambiarla |
|---|---|---|
| `GITHUB_USERNAME`, `GITHUB_TOKEN` | ninguno | Para descargar `kotlin-utils` |
| `DOCKER_API_VERSION` | `1.44` | `quarkusIntTest` falla por la versión de la API de Docker |
| `LOKI_HOST`, `LOKI_PORT`, `SERVICE_NAME`, `ENVIRONMENT` | ninguno | Las pide la configuración de Fluent Bit |

En GitHub Actions, el workflow usa el `GITHUB_TOKEN` del repositorio, que está pensado para los paquetes del propio repositorio. Si no puede descargar `kotlin-utils` (401 o 403), guarda un token personal (classic) con `read:packages` como secreto **`PACKAGES_TOKEN`**: el workflow lo usa en su lugar.

### Docker

El token entra como secreto de BuildKit, así que no queda en ninguna capa:

```bash
docker build \
  --secret id=gh_user,env=GITHUB_USERNAME \
  --secret id=gh_token,env=GITHUB_TOKEN \
  -t kotlin-quarkus-blueprint .

docker run -p 8080:8080 --stop-timeout 30 \
  -e DB_HOST=host.docker.internal -e DB_NAME=app -e DB_USER=postgres -e DB_PASSWORD=postgres \
  kotlin-quarkus-blueprint
```

`host.docker.internal` es tu máquina en Docker Desktop; en otro sitio pon el host de la base.

## Logs y trazas

Una línea es un objeto JSON plano en la salida estándar:

```json
{"time":"2026-12-29T15:04:05.123Z","level":"info","service":"kotlin-quarkus-blueprint","step":"http.server","message":"POST /users 201","thread":"quarkus-virtual-thread-4","instance":"7f3a2c1b9d0e","trace_id":"…","span_id":"…","method":"POST","route":"/users","status":201,"duration_ms":12,"headers":"user-agent=curl/8.7.1; content-type=application/json"}
```

- `step` dice qué escribió la línea: `http.server`, `http.client`, `audit`, `outbox_relay`, `link_account`… y `framework` para las de Quarkus y las librerías.
- `level` va en minúsculas. Solo lo escrito durante el arranque, antes de que la aplicación esté lista (migraciones), sale con `level` en mayúsculas y sin `step`.
- Una petición que termina en 503 o 504 queda en `warn`: hay demasiada carga o falla otro servicio. Los demás 5xx quedan en `error`.
- Los correos se enmascaran (`a***@example.com`), y los atributos cuyo nombre contiene `password`, `token`, `secret`, `authorization`, `cookie`, `credential` o `api_key`.
- `X-Trace-Id` en la respuesta es el `trace_id` de sus líneas, también de las entregas de `publish` que provocó.
- Las líneas HTTP (`http.server` y `http.client`) se escriben fuera del hilo de la petición. Como máximo **10.000** esperan su turno; menos si son grandes (unos 40 MB en total); si la salida no da abasto, las siguientes **se descartan** y una línea `warn` con `step` `http_log` dice cuántas (`dropped`).

Las trazas usan OpenTelemetry (W3C Trace Context): un span por petición, consulta SQL, llamada saliente, paso de saga y entrega de evento.

`observability/fluent-bit/` lleva las líneas a Loki desde el driver `fluentd` de Docker. Las etiquetas son solo `service`, `environment` y `level`; lo demás se filtra con `| json`.

## Depurar una integración

1. Prende el log del cliente: `HTTP_LOG_CLIENT_ACCOUNT=true` o `HTTP_LOG_CLIENT_NOTIFICATION=true`. Si además necesitas los cuerpos, `HTTP_LOG_ERROR_BODY=true`.
2. Redeploy.
3. Reproduce el fallo y guarda el `X-Trace-Id` de la respuesta.
4. Busca en Loki por ese id:

   ```logql
   {service="kotlin-quarkus-blueprint", environment="prod"} | json | trace_id="<X-Trace-Id>"
   ```

   Ahí están la línea `http.server` de la petición y una `http.client` por cada intento, con `status` o `error_type`, `duration_ms` y las cabeceras.
5. Apaga las variables y redeploy.

`HTTP_LOG_ERROR_BODY` solo actúa cuando la respuesta es 400 o más: añade `request_body` y, en las llamadas salientes, `response_body`, recortados. Vale para las peticiones entrantes y para los clientes con el log prendido. No lo dejes puesto en producción: enmascara credenciales y correos, así que nombres, documentos o teléfonos quedan escritos.

## Apagado

Tras `SIGTERM`:

1. `/health/ready` responde `503`, los jobs se pausan y el relay no toma más eventos.
2. Durante `SHUTDOWN_DELAY` se siguen atendiendo peticiones.
3. Las nuevas reciben `503` (salvo `/health`) y las que están en vuelo tienen `SHUTDOWN_TIMEOUT` (20 s) para terminar.
4. Las entregas de `publish` y `notify` en curso tienen 5 s.
5. Se escriben las líneas de log pendientes; si la salida está atascada, se esperan 2 s más.

El presupuesto es `SHUTDOWN_DELAY` + `SHUTDOWN_TIMEOUT` + 5 s de entregas + hasta 2 s de logs: **27 s** con los valores por defecto, así que da al contenedor **30 s**. Si subes cualquiera de los dos, sube también ese plazo. Docker, Docker Swarm y Dokploy dan 10 s por defecto:

| Dónde | Ajuste |
|---|---|
| Compose o stack de Swarm | `stop_grace_period: 30s` en el servicio |
| `docker service create` / `update` | `--stop-grace-period 30s` |
| Dokploy (corre sobre Swarm) | El mismo plazo de 30 s: `stop_grace_period` en Compose, o el ajuste de Swarm de la aplicación |
| `docker run` / `docker stop` | `--stop-timeout 30` / `-t 30` |

Una petición que dure más que `SHUTDOWN_TIMEOUT` se corta. Vincular una cuenta puede esperar hasta 28 s solo en conexiones y respuestas del otro servicio, con los valores por defecto, así que puede quedar cortada y **dejar una cuenta creada en el servicio remoto** sin usuario que la tenga. Queda el rastro `Timed out waiting for graceful shutdown` y la línea `http.server` de `/users/{id}/account` con `error_type`. No cuentes con una línea de la saga, porque el proceso puede terminar antes, y la línea `http.server` no dice de qué usuario era.

## Pruebas

```bash
./gradlew ktlintFormat                       # corrige el estilo
./gradlew build                              # estilo y pruebas
./gradlew test --tests '*LinkAccount*'       # solo algunas
./gradlew quarkusIntTest                     # contra el jar, en perfil prod
./scripts/check-logs.sh                      # de la app en un contenedor hasta Loki
./scripts/check-shutdown.sh                  # docker stop con una petición en vuelo
IMAGE=<imagen> ./scripts/check-shutdown.sh   # lo mismo sobre una imagen ya construida
./scripts/load/peak.sh                       # prueba de carga
```

| Nivel | Qué prueba | Necesita |
|---|---|---|
| Casos de uso y reglas | El negocio, con los dobles de `src/test/.../fakes/` | Nada |
| `@QuarkusTest` | HTTP, base de datos, eventos y clientes (contra WireMock) | Docker |
| `ArchitectureTest`, `MigrationVersionsTest` | Las reglas de dependencias, hilos y migraciones | Nada |
| `quarkusIntTest` | El contrato de logs y el apagado del jar | Docker |
| `scripts/check-*.sh` | Lo mismo en contenedores, con Fluent Bit y Loki | Docker y `python3` |

La **prueba de carga** comprueba que, con la base saturada, el servicio rechaza rápido y se recupera. Qué hace, sus umbrales y los resultados están en [scripts/load/README.md](scripts/load/README.md).

## Límites conocidos

- El ejemplo **no trae autenticación ni autorización**.
- El enmascarado de correos no cubre la parte local entre comillas (`"ana smith"@x.com`), y no se enmascaran documentos, teléfonos ni nombres.
- El outbox guarda el evento tal cual, **con datos personales** (nombre y correo). Las filas entregadas se borran a los 7 días; las que agotan sus intentos (`FAILED`) se quedan hasta que alguien las revise.
- Un handler de `publish` **puede ejecutarse más de una vez**: usa `delivery.id` como clave de idempotencia. Sus llamadas necesitan timeouts muy por debajo de los 60 s que dura la reserva de una fila, o se vuelve a entregar mientras sigue corriendo.
- La pila de `undo` de `saga` vive en memoria: si el proceso muere a la mitad, no se compensa.
- Si el servicio de cuentas tarda más que los dos intentos de creación, el borrado puede llegarle antes de que termine de crear. **Ese servicio debe recordar las claves borradas** y no crear después una cuenta con una de ellas; si no, queda una cuenta sin usuario.
- Un corte brusco (`SIGKILL`, falta de memoria) pierde las líneas en cola: hasta `LOG_ASYNC_QUEUE_LENGTH`, las que esperaban sitio y hasta 10.000 líneas HTTP que aún no habían entrado.
- Si nadie lee la consola del contenedor y se llena, el apagado espera hasta que la plataforma lo mate.
- `notify` puede perder avisos: si el servicio se detiene, si el handler falla o si ya hay 100 entregas en curso.

## `kotlin-utils` en este servicio

| Pieza | Dónde se usa |
|---|---|
| `saga` | `core/usecase/LinkAccountUseCase` |
| `Step`, `UndoableStep` | `core/step/SaveAccount`, `core/step/CreateAccount` |
| `StepObserver` | `infra/config/OtelStepObserver`: un span por paso |
| `Parallel` y `ContextPropagator` | `infra/config/ConcurrencyConfig`, `core/usecase/GetUserProfileUseCase` |
| `retry` | `infra/client/IdempotentCalls` |
| `validate` | `core/domain/UserRules` |
| `PlatformException`, `ErrorKind` | errores de `core/`, `api/exception/PlatformExceptionMapper` |
| `HttpException` | `infra/client/DownstreamErrorMapper` |
| `ErrorResponse` | `api/exception/` |
| `JsonStructuredLogger`, `TraceProvider` | `infra/config/LoggerConfig`, `infra/config/ContractFormatter` |
| `Redactor`, `DefaultRedactor` | `infra/config/PersonalDataRedactor`, `infra/config/HttpLogSanitizer` |
| `threadLabel` | filtros de log HTTP |
