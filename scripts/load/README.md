# Prueba de pico

Comprueba que, cuando llegan más peticiones de las que la base puede atender, el servicio rechaza rápido con `503 DATABASE_BUSY` en vez de dejar a todos esperando una conexión, y que se recupera cuando el pico termina.

```bash
./scripts/load/peak.sh            # con la lib sin publicar: ./scripts/load/peak.sh -PuseMavenLocal
```

Necesita Docker. Tarda cerca de dos minutos (con las imágenes ya descargadas) y borra al terminar todo lo que crea (contenedores y red `sdd-load-*`, copia temporal del proyecto). **Termina con código distinto de cero si no se cumple alguno de los umbrales.**

## Qué hace

- Construye el jar y lo corre en un contenedor de **1 CPU y 1 GB**, con pool de 20 conexiones (19 cupos de admisión), Postgres 16 y OTel apagado.
- `peak.js` (k6) lanza tres fases seguidas: **200 usuarios 10 s → 3.000 usuarios 20 s → 200 usuarios 10 s**. Cuenta cada respuesta por fase y por resultado: `ok`, `busy_503` (503 con código `DATABASE_BUSY`), `http_500` y `other`.
- Lo corre dos veces: contra `GET /users/{id}` y contra una consulta de 50 ms.
- La consulta de 50 ms sale de `SlowQueryResource.kt`, que **no es parte del servicio**: el script lo compila dentro de una copia temporal del proyecto. No toca `src/` ni `build/` del repositorio.
- k6 corre dentro de la red de Docker. Por un puerto publicado en macOS, el proxy del host cortaba parte de las 2.800 conexiones que se abren a la vez (2.006 y 393 `connection reset` en una corrida) y eso se contaba como error del servicio.

## Umbrales

| Umbral de k6 | Qué exige |
|---|---|
| `unexpected: rate==0` | En toda la corrida solo hay 200 y 503 `DATABASE_BUSY`: ningún 500, ningún otro estado, ningún error de conexión |
| `unfinished: count==0` | No queda ninguna petición sin respuesta: la que k6 interrumpe al agotarse `gracefulStop` hace fallar la corrida |
| `after_settled_requests: count>100` | La recuperación se mide con más de 100 peticiones terminadas: sin muestras, la tasa de errores pasaría sola |
| `after_settled_errors: rate==0` | Desde 3 s después de empezar la última fase, 0 % de errores |
| `busy_ms: p(99)<3000` | El p99 de los rechazos está por debajo de 3 s |

Los tiempos de los rechazos y el corte de los 3 s se miden con el reloj, desde antes de `http.get`, así que incluyen abrir la conexión (`http_req_duration` la deja fuera). Los «p99 de las correctas» de las tablas siguen siendo `http_req_duration`.

Cada fase da 10 s (`gracefulStop`) a las peticiones en vuelo para terminar, varias veces la respuesta legítima más lenta (los 2 s de espera de admisión más el camino). Con `constant-vus` no hay rampas (`gracefulRampDown` no aplica).

Los 3 s de margen de la última fase son la espera de admisión (2 s) más holgura: las primeras peticiones de esa fase llegan con la cola del pico todavía delante (ver abajo).

## Resultados (29-12-2026)

Portátil con Docker Desktop, dos corridas; cada celda da las dos. Todos los umbrales se cumplieron en ambas, sin peticiones sin respuesta. Sirven para comparar órdenes de magnitud, no como referencia de producción.

### `GET /users/{id}`

| Fase | Peticiones | Errores | p99 de las correctas |
|---|---|---|---|
| 200 usuarios | 199.638 / 205.401 | 0 | 68 / 52 ms |
| 3.000 usuarios | 374.204 / 393.458 | 0 | 262 / 267 ms |
| 200 usuarios | 221.825 / 223.844 | 0 | 48 / 49 ms |

Ningún rechazo: la consulta es tan corta que 19 cupos alcanzan para 3.000 usuarios (unas 19.000 peticiones por segundo).

### Consulta de 50 ms

| Fase | Peticiones | Correctas | 503 `DATABASE_BUSY` | 500 | Otros | p99 de las correctas |
|---|---|---|---|---|---|---|
| 200 usuarios | 3.753 / 3.769 | todas | 0 | 0 | 0 | 612 / 621 ms |
| 3.000 usuarios | 30.432 / 30.431 | 7.139 / 7.122 | 23.293 / 23.309 (76,5 % / 76,6 %) | 0 | 0 | 2.366 / 2.292 ms |
| 200 usuarios | 3.269 / 3.253 | 3.088 / 3.072 | 181 / 181 (5,5 % / 5,6 %) | 0 | 0 | 611 / 598 ms |
| ↳ desde los 3 s | 2.527 / 2.511 | todas | 0 | 0 | 0 | |

Los 503 tardaron p50 2.156 / 2.125 ms, **p99 2.519 / 2.608 ms** y máximo 2.601 / 2.709 ms.

Cómo leerlo:

- **Ningún 500 y ningún error de conexión.** Todo rechazo es un 503 `DATABASE_BUSY`, que llega en 2 s (`DB_ADMISSION_TIMEOUT`) más el camino de vuelta.
- **El 76 % de rechazos en el pico es el esperado, no una falla.** Con 19 cupos y 50 ms por consulta la base atiende unas 380 peticiones por segundo; durante el pico se atendieron cerca de 355. El resto no cabe y se rechaza.
- **Es más que el 37,6 % del prototipo sin control de admisión, y no son comparables.** Allá cada usuario esperaba 5 s una conexión antes de fallar; aquí recibe un 503 en 2 s y vuelve a intentar, de modo que hay más intentos y más rechazos para el mismo trabajo atendido.
- **La última fase no da 0 % si se cuenta entera: da cerca de 5,6 %.** Todos sus rechazos son la primera petición de alguno de sus 200 usuarios, enviadas en los primeros 3-5 ms de la fase, cuando todavía tienen delante a quienes esperaban desde el pico (los cupos se entregan por orden de llegada). Después de esas no falla ninguna; por eso el umbral cuenta desde los 3 s.
