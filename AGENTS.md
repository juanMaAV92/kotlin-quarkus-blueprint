# Reglas para escribir código aquí

Solo lo que ningún test puede comprobar. El resto está en el [README](README.md), y las reglas de capas, hilos, transacciones y migraciones ya las verifican `./gradlew build` y sus tests.

Antes de dar algo por terminado: `./gradlew ktlintFormat build`. Si tocas logs o apagado, también `quarkusIntTest`.

## Qué usar

- Todo cabe en la base: una función con `tx.write`. No uses `saga` para deshacer lo que el rollback ya deshace.
- Cambia algo en otro servicio y en la base, y el cliente espera el resultado: `saga`. Cada paso es una clase de `core/step/`: `Step`, o `UndoableStep` si cambia algo que haya que revertir. Cada `undo` tolera `null` y que la acción no se haya aplicado. El otro servicio debe recordar las claves borradas: el borrado puede llegarle antes de que termine de crear.
- Debe pasar sí o sí tras el commit y el cliente no espera: `events.publish`.
- Se puede perder: `events.notify`.
- Varias lecturas externas independientes: `Parallel`, fuera de la transacción.

## Eventos y llamadas remotas

- Un handler se ejecuta más de una vez: debe tolerar repetidos. Manda `delivery.id` como clave de idempotencia a quien no deba actuar dos veces.
- Los clientes que llama un handler llevan timeouts muy por debajo de los 60 s de la reserva.
- No cambies el `name` de un handler ni el `@EventName` de un evento con filas pendientes.
- Un campo nuevo de un evento necesita valor por defecto: hay eventos guardados sin él.
- Solo se reintenta lo idempotente. Antes de reintentar un `POST`, asegura que el otro servicio acepte una clave.
- Cada cliente nuevo lleva su log apagado y sus timeouts (receta en el README).
- El evento guarda lo que le pongas: no metas datos personales que el handler no necesite.

## Base de datos

- Sin N+1: nada de consultar dentro de un bucle. Consulta agrupada y arma el resultado en memoria; si es un listado nuevo, añade su prueba de cantidad de consultas como `QueryCountTest`.
- Listas grandes de ids con `= ANY(:ids)` (un solo parámetro), no con `IN` de miles de parámetros.
- Una migración aplicada no se edita: se añade otra.
- Con varias instancias o servicio en convivencia, las migraciones deben servir a la versión anterior mientras sigue corriendo.
- Cada entidad editable lleva `@Version`.

## Logs

- Nunca datos personales en `message` ni en atributos: el enmascarado solo reconoce correos y claves de credenciales.
- No registres el mensaje de una excepción de un cliente HTTP: puede traer la respuesta del otro servicio.

## En qué nivel probar

| Qué | Dónde |
|---|---|
| Reglas y decisiones de un caso de uso, fallos incluidos | Test de unidad con los dobles de `fakes/` |
| SQL, constraints, transacciones, eventos, HTTP | `@QuarkusTest` |
| Lo que solo existe en el jar en perfil `prod` (logs, apagado) | `quarkusIntTest` |

Prueba el comportamiento, no que se llamó a un doble. Los tests comparten la base: usa correos únicos (`uniqueEmail`).
