# Fases del proyecto y pruebas antes de contratar S3

Este documento sirve para llevar el control del proyecto fase por fase y para probar que todo funciona **antes** de pagar S3. Sigue el orden del [Plan del proyecto: Bóveda Fiscal](https://claude.ai/artifact/1UwDxDfMvwKbNGLdvdDhZn): la API central guarda los archivos a través de la interfaz `AlmacenDocumentos`, primero en disco local y después en S3 con Object Lock. Como la ruta lógica es la misma en las dos implementaciones, casi todo se puede probar sin AWS.

**Regla principal:** nada llega a un bucket COMPLIANCE hasta que haya pasado por disco local, por un S3 simulado y por un bucket de prueba en GOVERNANCE. Un error en COMPLIANCE no se puede borrar durante 10 años.

## Resumen

| Fase | Qué se prueba | ¿Usa S3 real? | Sale con |
|---|---|---|---|
| 0. Confirmar | Versiones de Odoo, campo de estado DTE, volumen real | No | Preguntas abiertas resueltas y tamaño medido |
| 1. Piloto local | Módulo + API con un cliente, guardando en disco | No | Un cliente completo, sin duplicados |
| 2. Despliegue local | Los 10 clientes y el cliente grande (130 mil facturas) en disco | No | Conteos cuadrados en todos |
| 3A. S3 simulado | `AlmacenDocumentos` para S3 contra moto o MinIO | No | Mismos resultados que en disco |
| **Decisión 1** | Abrir la cuenta AWS de la bóveda y crear el bucket de prueba | | |
| 3B. Bucket de prueba | GOVERNANCE, retención de 1 día, permisos reales, velocidad real | Sí, de prueba | Todas las pruebas aprobadas |
| **Decisión 2** | Crear el bucket real en COMPLIANCE (no se puede deshacer) | | |
| 3C. Bucket real | Copia de lo local a S3 y verificación del 100 % | Sí | 100 % verificado |
| 4. Portal | Usuarios por cliente, URLs firmadas | Sí | Usuarios piloto |
| 5. Aviso (opcional) | Casi tiempo real | Sí | Solo si hace falta |

Las fases 3A y 2 pueden avanzar en paralelo: 3A solo necesita el código, no los clientes.

## Cómo llevar el control

Por cada fase, copie esta tabla al final del documento (sección "Bitácora de fases") y llénela al cerrar:

| Fase | Fecha inicio | Fecha cierre | Responsable | Resultado (aprobado / no aprobado) | Evidencia (reportes, CSV, capturas) | Pendientes |
|---|---|---|---|---|---|---|

Una fase solo se cierra cuando **todas** sus pruebas están aprobadas. Si una falla, se corrige y se repite esa prueba; no se pasa a la siguiente fase con pendientes, salvo que se anoten como aceptados.

---

## Fase 0. Confirmar

**Objetivo.** Saber exactamente qué hay en cada Odoo antes de escribir código para él.

**Entregables**
- Respuestas a las "Preguntas abiertas" del plan: versión de Odoo de cada cliente, campo y valores del estado DTE, dónde están el JSON y el PDF, cliente piloto.
- Reporte de `boveda_sync.py --modo diagnostico` de cada cliente (no lee archivos ni toca S3).
- Una hoja con el volumen real por cliente: documentos, archivos, GB y adjuntos descartados por reenvíos.

**Pruebas**

| Prueba | Cómo | Aprobado si |
|---|---|---|
| Diagnóstico por cliente | `--modo diagnostico` en cada EC2 | Corre sin error y muestra columnas, mimetypes y conteos |
| Archivos existen | `--modo historico --dry-run --sin-aws` en el piloto y en el cliente grande | `errores = 0` (o cada faltante queda anotado) |
| Volumen real | `bytes_subidos` del resumen del dry-run | Hay un número de GB y de archivos por cliente |
| Impacto del dry-run | Medir CPU de la EC2 y tiempo de respuesta de Odoo durante el dry-run | No hay quejas ni subida notable de latencia |

**Lista de verificación**
- [ ] Versión de Odoo y edición de los 10 clientes
- [ ] Campo de estado DTE y valores de PROCESADO, INVALIDADO y RECHAZADO
- [ ] Ubicación y nombres de JSON y PDF (adjunto normal o campo binario)
- [ ] Diagnóstico guardado de cada cliente
- [ ] Dry-run completo del piloto y del cliente grande
- [ ] Tabla de volumen real por cliente
- [x] Cliente piloto elegido (IPCOM, `odoo19.ipcomla.net`, producción)

**Criterio de salida.** Todas las preguntas abiertas tienen respuesta y el volumen está medido. Con ese volumen se recalcula la tabla de costos del plan.

**Costo S3 evitado.** Todo: esta fase no necesita AWS.

---

## Fase 1. Piloto local

**Objetivo.** Probar el flujo completo (módulo, API, índice y almacén) con un solo cliente, guardando en disco local.

**Entregables**
- Módulo `boveda_fiscal` para la versión del piloto, con `/info`, `/documentos` y `/adjuntos/{id}`.
- API Spring Boot con Flyway `V1`, sincronizador con checkpoints, ventana nocturna y ritmo por cliente.
- `AlmacenDocumentos` en disco local, con la ruta definitiva y las versiones en `_versiones/`.
- Pruebas automáticas con Testcontainers (Postgres) y un Odoo de prueba de la misma versión.
- Un generador de datos simulados: una base Odoo de prueba con **130 mil asientos y 260 mil adjuntos** (JSON y PDF de tamaños reales, con reenvíos, invalidados, rechazados y algunos archivos faltantes a propósito).

**Pruebas funcionales** (Odoo de prueba y luego el piloto real)

| Prueba | Aprobado si |
|---|---|
| Sincronización manual de un rango de fechas | Guarda exactamente los archivos esperados (comparar contra el diagnóstico) |
| Repetir la misma sincronización | No descarga ni guarda nada nuevo |
| Reenvío idéntico | No crea versión |
| PDF corregido | Crea versión nueva y el índice marca la vigente |
| PROCESADO que pasa a INVALIDADO | Cambia el estado, guarda la historia y suma los archivos de invalidación |
| Documento RECHAZADO | No aparece en el índice ni en disco |
| Adjunto de otro modelo o de un RECHAZADO pedido por id | El módulo responde 404 |
| JSON que no corresponde al documento | Queda como anomalía, no como oficial |
| Archivo faltante en el filestore | Queda como anomalía y la corrida sigue |
| Cortar la corrida a la mitad (matar el proceso) | Al relanzar sigue desde el checkpoint, sin duplicados |
| Llega el fin de la ventana | Guarda el checkpoint y para limpio |
| Dos corridas a la vez del mismo cliente | La segunda no arranca (candado) |
| Llave de API incorrecta o de otro cliente | 401 o 403, y no se guarda nada |

**Pruebas de volumen** (con los 130 mil asientos simulados, sin tocar un Odoo real)

| Prueba | Aprobado si |
|---|---|
| Carga inicial completa a 3 archivos/s | Termina, y el conteo de `archivo` es igual a los esperados menos los faltantes a propósito |
| Carga repartida en "noches" (ventana simulada) | Cada noche sigue donde quedó; ningún archivo guardado dos veces |
| SHA-256 de todo lo guardado | Recalcular el 100 % en disco coincide con el índice |
| Tiempo de consulta de `/documentos` | Cada página de 200 tarda lo mismo al principio y al final (no se degrada) |
| Espacio en disco | Coincide con lo estimado en la fase 0 (±10 %) |

**Prueba de impacto** (piloto real)
- Medir el p95 de respuesta de Odoo antes y durante la corrida. **Aprobado si** la diferencia no es perceptible para los usuarios.

**Lista de verificación**
- [ ] Módulo instalado en el Odoo de prueba y en el piloto
- [ ] Todas las pruebas funcionales aprobadas
- [ ] Generador de 130 mil asientos listo y probado
- [ ] Pruebas de volumen aprobadas
- [ ] Prueba de impacto en el piloto aprobada
- [ ] Ritmo medido (archivos por segundo) anotado
- [ ] Prueba en seco (solo listado) contra el cliente grande, con el tiempo anotado

**Criterio de salida.** El piloto quedó completo en disco, `verificar` no muestra diferencias y repetir cualquier corrida no duplica nada.

**Costo S3 evitado.** Si estas pruebas se hicieran en S3 desde el principio, cada carga completa del cliente grande de prueba serían unos 260 mil PUT (≈ 1,30 USD) y unos 15 GB guardados. Es poco dinero, pero en un bucket COMPLIANCE esos 15 GB se quedarían 10 años (≈ 40 USD en Standard a lo largo de 10 años, por cada carga de prueba repetida). En esta fase solo se paga el disco local (EBS de 100 GB ≈ 8 USD al mes).

---

## Fase 2. Despliegue local

**Objetivo.** Tener los 10 clientes respaldados en disco local, incluido el cliente grande, con el incremental nocturno funcionando.

**Entregables**
- Ramas del módulo para cada versión de Odoo que haya (14.0, 16.0, 17.0…).
- Registro de los 10 clientes con su ventana nocturna escalonada.
- Carga inicial terminada de todos, y el incremental corriendo cada noche.
- Verificación semanal programada.

**Pruebas**

| Prueba | Aprobado si |
|---|---|
| Carga inicial de cada cliente | Conteos por mes y estado iguales entre Odoo (`/info`) y el índice |
| Cliente grande en varias noches | Termina dentro del número de noches estimado; latencia de Odoo sin cambio notable |
| Incremental: factura nueva de día | Aparece en el índice la noche siguiente |
| Incremental: invalidación de día | Cambia el estado la noche siguiente |
| Incremental: PDF corregido sin cambio de `write_date` | Se detecta por `adjunto_despues_de_id` |
| Una noche con un Odoo caído | Los demás clientes siguen; ese cliente se pone al día la noche siguiente |
| Verificación semanal | Sin diferencias, o cada diferencia explicada en anomalías |
| Restaurar un documento | Se encuentra por número de control o código de generación y el SHA-256 coincide |
| Dos semanas seguidas sin intervención | Todas las corridas terminan sin errores nuevos |

**Lista de verificación**
- [ ] Módulo instalado en los 10 clientes
- [ ] Carga inicial terminada en los 10
- [ ] Cliente grande terminado, con noches y ritmo anotados
- [ ] Incremental probado con factura nueva, invalidación y PDF corregido
- [ ] Dos semanas de corridas nocturnas sin errores nuevos
- [ ] Volumen total real anotado (GB y archivos), para el cálculo final de S3

**Criterio de salida.** Los 10 clientes tienen conteos cuadrados y dos semanas de incremental estable. A partir de aquí lo único que cambia al pasar a S3 es dónde se guardan los bytes.

**Costo S3 evitado.** Con el volumen del plan (unos 60 GB y 1 millón de archivos): ≈ 5 USD de PUT por la carga inicial y ≈ 1,40 USD al mes de almacenamiento. El ahorro real es no tener que volver a subir todo a COMPLIANCE si en esta fase se descubre un error de rutas, de nombres o de selección de adjuntos. Una carga completa equivocada en COMPLIANCE serían unos 60 GB bloqueados 10 años, de 30 a 165 USD según la clase de almacenamiento, sin forma de borrarlos.

---

## Fase 3A. S3 simulado

**Objetivo.** Escribir y probar la implementación S3 de `AlmacenDocumentos` sin cuenta AWS.

**Con qué se simula**
- **moto en modo servidor** (`moto_server`), que ya se usó para probar `boveda_sync.py` 1.0 y 1.1. Soporta Object Lock y versionado. Es la opción recomendada.
- **MinIO** como segunda opción, si se quiere un servidor más parecido a producción. La edición comunitaria pasó a mantenimiento y ya no publica binarios oficiales (ver [Docker](https://www.docker.com/blog/minio-end-of-life-how-to-stay-patched-and-audit-ready-with-docker-els/)), así que habría que usar una imagen mantenida por terceros. Revise eso antes de depender de MinIO.

**Entregables**
- `AlmacenS3`, con una sola petición por archivo (los DTE pesan decenas de KB, no necesitan subida por partes), SHA-256 validado por S3 y metadatos (cliente, código de generación, SHA-256).
- Herramienta de copia disco local → S3 que compara hashes (la que se usará en la fase 3C).
- Las mismas pruebas automáticas de la fase 1, corriendo contra disco y contra S3 simulado.

**Pruebas**

| Prueba | Aprobado si |
|---|---|
| Suite de la fase 1 contra S3 simulado | Mismos resultados que contra disco |
| Copia de un cliente de disco a S3 simulado | 100 % de los SHA-256 coinciden |
| Repetir la copia | No sube nada (idempotente) |
| PDF corregido | Misma llave, versión nueva; la anterior sigue ahí |
| Intentar borrar un objeto bloqueado | Rechazado |
| Subir con un SHA-256 que no coincide | Rechazado y queda como error (si el simulador no lo valida, esta prueba pasa a la fase 3B) |
| Archivo de más de 16 MB | Sube por partes y su SHA-256 coincide |
| Copia de los 130 mil simulados (260 mil objetos) | Termina, se puede cortar y reanudar sin duplicados |
| Corte de red a mitad de una subida | Reintenta, sin objetos a medias |

**Lo que el simulador no prueba** (queda para la fase 3B): permisos IAM y política del bucket entre cuentas, velocidad real de subida, costos, y que la retención de COMPLIANCE realmente no se pueda acortar.

**Lista de verificación**
- [x] `AlmacenS3` escrito
- [x] Suite de pruebas pasando contra disco y contra S3 simulado
- [x] Herramienta de copia con verificación de hashes probada
- [ ] Copia de 260 mil objetos simulados aprobada

**Criterio de salida.** La implementación S3 pasa exactamente las mismas pruebas que la de disco.

**Costo S3 evitado.** Todo: corre en la máquina de desarrollo.

---

## Decisión 1: contratar AWS para la bóveda y crear el bucket de prueba

Se toma cuando están aprobadas **las fases 1 y 3A** (no hace falta esperar a que termine la fase 2).

- [ ] Fase 1 cerrada
- [ ] Fase 3A cerrada
- [ ] Cuenta AWS de la bóveda abierta, con MFA en la cuenta raíz y alerta de facturación (por ejemplo, avisar al pasar de 10 USD al mes)
- [ ] Región elegida

Costo esperado del bucket de prueba: centavos al mes. Incluso subiendo el cliente grande completo una vez (≈ 260 mil PUT y 15 GB por un mes) es menos de 2 USD.

---

## Fase 3B. Bucket de prueba (GOVERNANCE, 1 día)

**Objetivo.** Probar con AWS real todo lo que el simulador no cubre, en un bucket donde los errores sí se pueden borrar.

**Entregables**
- Bucket `boveda-fiscal-NOMBRE-prueba` creado con los pasos de [GUIA_BUCKET.md](GUIA_BUCKET.md), pero con **GOVERNANCE y retención de 1 día**.
- Rol IAM de la API con permiso de escribir, sin permiso de cambiar la configuración ni la retención.
- Reporte de velocidad real y del costo real del mes.

**Pruebas**

| Prueba | Cómo | Aprobado si |
|---|---|---|
| Configuración del bucket | `get-object-lock-configuration`, `get-bucket-versioning`, `get-bucket-encryption`, `get-public-access-block` | GOVERNANCE, 1 día, versionado activo, cifrado y acceso público bloqueado |
| Retención en cada objeto | `head-object` de un objeto subido | `ObjectLockMode = GOVERNANCE` y fecha de retención = subida + 1 día |
| Borrar sin permiso especial | `delete-object --version-id` con el rol de la API | Rechazado |
| Borrar con permiso especial | Administrador con `--bypass-governance-retention` | Se puede (demuestra que la prueba se puede limpiar) |
| Cambiar retención con el rol de la API | `put-object-retention` | Rechazado |
| Prefijo de otro cliente | Subir a `otro-cliente/...` | `AccessDenied` (si se usan prefijos por cliente) |
| SHA-256 incorrecto | Subir con un checksum que no coincide | S3 rechaza |
| Piloto completo | Copia de disco a S3 de prueba + verificación | 100 % de los SHA-256 coinciden |
| Velocidad real | Copiar el cliente grande completo, o al menos 20 mil archivos | Anotar archivos por segundo; confirmar en cuántas noches entra |
| Descarga | Bajar una muestra de 100 archivos y recalcular el SHA-256 | Todos coinciden |
| Ciclo de vida | `get-bucket-lifecycle-configuration` | Reglas como en `politicas/ciclo-de-vida.json` (las transiciones de 90 días no se pueden esperar; solo se revisa la configuración) |
| Costo | Billing o Cost Explorer al cabo de unos días | Coincide con lo estimado |

**Lista de verificación**
- [ ] Bucket de prueba creado y configuración revisada
- [ ] Todas las pruebas de permisos aprobadas
- [ ] Piloto copiado y verificado al 100 %
- [ ] Velocidad real anotada
- [ ] Costo real revisado
- [ ] Ruta final confirmada: `cliente_id/año/mes/tipo_dte/codigo-generacion.{json,pdf}` (en COMPLIANCE ya no se podrá cambiar)
- [ ] Códigos de cliente definitivos (son la primera carpeta y se quedan 10 años)

**Criterio de salida.** Todas las pruebas aprobadas y ninguna sorpresa de costo ni de velocidad.

**Costo S3 evitado.** Lo que se sube aquí se puede borrar. El mismo error en COMPLIANCE serían datos bloqueados 10 años.

---

## Decisión 2: crear el bucket real en COMPLIANCE

**Esto no se puede deshacer.** Una vez creado y con datos, nadie (ni la cuenta raíz) puede borrar los objetos ni acortar la retención durante 10 años.

Se toma solo cuando:
- [ ] Fase 2 cerrada (los 10 clientes en disco con conteos cuadrados)
- [ ] Fase 3B cerrada
- [ ] Dos personas revisaron la configuración: región, nombre del bucket, modo COMPLIANCE, **10 años** (no 10 días ni 1 año), cifrado, ciclo de vida y política
- [ ] Respondida la pregunta abierta de si los 10 años cuentan desde la emisión o desde el guardado
- [ ] Nada de prueba (`_prueba/`, `p.txt`, datos simulados) va a ir al bucket real
- [ ] La API apunta al bucket correcto en el ambiente correcto

---

## Fase 3C. Bucket real (COMPLIANCE, 10 años)

**Objetivo.** Pasar lo que ya está en disco a S3 y dejar a S3 como almacén principal.

**Pasos**
1. Crear el bucket real con [GUIA_BUCKET.md](GUIA_BUCKET.md) (COMPLIANCE, 10 años).
2. Copiar primero **un cliente pequeño** y verificar el 100 % antes de seguir.
3. Copiar los demás clientes, uno por uno, verificando cada uno.
4. Cambiar `AlmacenDocumentos` a S3 para las corridas nuevas.
5. Mantener el disco local unas semanas como respaldo, hasta que la verificación semanal pase dos veces seguidas contra S3.

**Pruebas**

| Prueba | Aprobado si |
|---|---|
| Configuración del bucket real | COMPLIANCE, 10 años, revisada antes de subir el primer objeto |
| `head-object` del primer objeto subido | `ObjectLockMode = COMPLIANCE` y retención hasta dentro de 10 años |
| Copia y verificación por cliente | 100 % de los SHA-256 coinciden con el índice |
| Incremental escribiendo en S3 | Una factura nueva aparece en S3 la noche siguiente |
| Verificación semanal contra S3 | Dos semanas seguidas sin diferencias |

**Lista de verificación**
- [ ] Bucket real creado y revisado
- [ ] Cliente pequeño copiado y verificado
- [ ] Los 10 clientes copiados y verificados
- [ ] API escribiendo en S3
- [ ] Dos verificaciones semanales limpias
- [ ] Disco local retirado o archivado

**Criterio de salida.** 100 % verificado en S3 y el incremental escribiendo ahí.

**Costo.** Con el volumen del plan: ≈ 5 USD una vez por las subidas y ≈ 1,40 USD al mes de almacenamiento, bajando a menos de 0,50 USD cuando el ciclo de vida mueva los archivos a clase fría. Precios de lista aproximados de us-east-1; confírmelos en [la página de precios de S3](https://aws.amazon.com/s3/pricing/) con el volumen real de la fase 2.

---

## Fases 4 y 5

Ya usan S3 y no cambian la decisión de contratarlo:

- **Fase 4, portal web.** Usuario por cliente, URLs firmadas de 5 minutos y auditoría de descargas. Sale con usuarios piloto.
- **Fase 5, aviso (opcional).** El módulo avisa de documentos nuevos para tener casi tiempo real. Solo si hace falta.

---

## Herramientas que ya existen

- `boveda_sync.py --modo diagnostico` y `--dry-run --sin-aws` sirven tal cual para la fase 0.
- `boveda_sync.py` 1.1 ya pasó, contra moto, las pruebas de lotes, ventana, cortes, reanudación, idempotencia y archivos grandes (ver "Probado" en el [README](README.md)). Esos casos sirven de lista para las pruebas de la API en las fases 1 y 3A.
- La sección "Prueba con UN cliente" del [README](README.md) es la receta para la fase 3B si se usa el script en vez de la API.

## Bitácora de fases

| Fase | Fecha inicio | Fecha cierre | Responsable | Resultado | Evidencia | Pendientes |
|---|---|---|---|---|---|---|
| 0 | 2026-12-04 | | Ariel González | En curso: falta para los otros 9 clientes | Respuestas de IPCOM en `modulo_odoo/boveda_fiscal/README.md`; conteo en seco del piloto (corrida 3) | Versión de Odoo, campo de estado y ubicación de archivos de los otros 9 clientes; diagnóstico y dry-run del cliente grande; tabla de volumen de todos |
| 1 | 2026-12-15 | | Ariel González | En curso: piloto completo y verificado, faltan pruebas con facturas reales y de volumen | Corridas 1 a 7 del índice local; 28 pruebas automáticas aprobadas (2026-12-21); ver "Evidencia de la fase 1" | Incremental con factura nueva, invalidación y PDF corregido; prueba de volumen de 130 mil; impacto p95; 8 facturas invalidadas sin JSON ni PDF original; dry-run del cliente grande |
| 2 | | | | | | |
| 3A | 2026-12-29 | | Ariel González | En curso: código y pruebas listos, falta la de volumen | Ver "Evidencia de la fase 3A" | Copia de 260 mil objetos simulados |
| Decisión 1 | | | | | | |
| 3B | | | | | | |
| Decisión 2 | | | | | | |
| 3C | | | | | | |

### Evidencia de la fase 3A

| Fecha | Qué | Resultado |
|---|---|---|
| 2026-12-29 | Pruebas automáticas | 70 aprobadas: 30 de sincronización contra S3 simulado (moto), 5 propias de S3 y 35 de disco y lógica |
| 2026-12-29 | Ensayo de copia con los archivos reales a moto, sobre una copia del índice | 2446 archivos de `piloto` (127,3 MB, 18 s) y 20 de `biggest`; repetir no subió nada; los 2466 descargados de vuelta coinciden en SHA-256. Ensayo borrado al terminar |
| 2026-12-29 | Índice real migrado a la versión 4 (tabla `copia_s3`) | La API sigue en modo disco, con los mismos totales. Respaldo previo en `api_central/datos/respaldo/indice_antes_v4.dump` |

Pendiente de 3A: la copia de volumen de 260 mil objetos simulados. El rechazo de un SHA-256 incorrecto por parte de S3
se prueba en la 3B.

### Evidencia de la fase 0

| Fecha | Qué | Resultado |
|---|---|---|
| 2026-12-16 | Preguntas abiertas para IPCOM (`sv_fe`, Odoo 19.0+e) | Respondidas: estado en `dte_estado`; JSON en el campo binario `json_report`; PDF en `pdf_report` y repetido en el chatter; invalidación en `reversion_json`, `reversion_firmado` y `reversion_sello`; notas de remisión (04) fuera porque salen de `stock.picking` |
| 2026-12-21 | Conteo en seco del piloto (corrida 3) | 1204 documentos (1177 PROCESADO, 27 INVALIDADO), 2446 archivos, 127,3 MB, 1261 adjuntos descartados (el PDF repetido del chatter) y 16 anomalías `falta_adjunto` |
| 2026-12-28 | Conteo en seco de Biggest (`biggest`, `servicios.ipcomla.net`, Odoo 18.0-20261015; corrida 9) | 32 378 documentos (32 308 PROCESADO, 70 INVALIDADO), 64 893 archivos, 2,75 GB, 12 269 adjuntos descartados y 3 anomalías `falta_adjunto` (PDF de invalidación). Todo es de noviembre y diciembre de 2026. El listado tardó 1 min 50 s, de día; la página de inicio de Odoo respondió entre 0,36 y 0,49 s durante la corrida (no es el p95). No se descargó ni guardó nada |

### Evidencia de la fase 1

Piloto: `odoo19.ipcomla.net` (**producción**), Odoo 19.0+e-20261014, módulo 19.0.1.1.0, cliente `piloto`.

| Fecha | Corrida | Qué se probó | Resultado |
|---|---|---|---|
| 2026-12-18 | 1 | Primera descarga, limitada a 20 archivos | 11 documentos y 20 archivos; paró por `limite_de_archivos` |
| 2026-12-21 | — | Pruebas automáticas (`./mvnw test`) con Postgres real y Odoo simulado | 28 de 28 aprobadas, incluidas las 7 de `verificar` |
| 2026-12-21 | 2 | `verificar` con la carga a medias | `solo_pendientes`: 20 de 20 archivos con el SHA-256 correcto y 1194 documentos por bajar |
| 2026-12-21 | 3 | Conteo en seco | Ver la fase 0 |
| 2026-12-21 | 4 | Carga inicial completa, de día (1,5 archivos/s) | 2426 archivos y 126 MB en 27 min; 0 errores; 14 anomalías nuevas |
| 2026-12-21 | 5 | `verificar` con la carga completa | `sin_diferencias`: 2446 de 2446 SHA-256 correctos y 1204 documentos iguales a Odoo |
| 2026-12-21 | 6 y 7 | Repetir todo (`rango` 2000-01-01 a 2099-12-31) dos veces | 2446 sin cambio, 0 descargados y 0 documentos nuevos; índice y disco siguen en 2446 archivos |
| 2026-12-21 | 8 | Relaciones entre documentos (cambio 1 del plan), rehechas desde el disco | 1223 JSON leídos; las 58 notas de crédito ligadas a su crédito fiscal (las 58 están en la bóveda); 27 códigos de invalidación buscables; 0 reemplazos (las 27 invalidaciones son de tipo 2) |
| 2026-12-21 | — | Pruebas automáticas después del cambio 1 | 35 de 35 aprobadas |

**Impacto:** las corridas 1 y 4 se hicieron de día contra producción, a 1,5 archivos/s, sin medir el p95 de Odoo. No hubo quejas conocidas, pero la prueba de impacto sigue pendiente; las siguientes cargas grandes van en la ventana nocturna.

**Ritmo medido:** 1,5 archivos/s de día (la mitad del ritmo nocturno), unos 77 KB/s; el listado completo de 1204 documentos tarda unos 4 s.

**Pruebas funcionales de `Fases.md` contra el piloto real**

| Prueba | Estado |
|---|---|
| Sincronización de un rango | Aprobada (corridas 6 y 7, sin bajar nada porque ya estaba todo) |
| Repetir la misma sincronización | Aprobada (corridas 6 y 7) |
| Archivo faltante: queda como anomalía y la corrida sigue | Aprobada (corrida 4: 8 documentos con `falta_adjunto` y la corrida terminó) |
| Documento RECHAZADO fuera del índice | Aprobada indirectamente: el índice solo tiene PROCESADO e INVALIDADO y cuadra con Odoo (corrida 5) |
| Reenvío idéntico, PDF corregido, PROCESADO que pasa a INVALIDADO, incremental | Pendientes en el piloto: necesitan que un usuario de facturación emita e invalide facturas. Aprobadas con el Odoo simulado |
| Cortar la corrida, fin de ventana, candado, llave incorrecta, 404 del módulo | Aprobadas con el Odoo simulado y en las pruebas del módulo; no se repitieron contra el piloto |

**Anomalías abiertas (16):** 8 facturas INVALIDADAS sin JSON ni PDF originales en Odoo. Sí tienen guardados los archivos de su invalidación. Son los asientos 92, 202, 432, 581, 638, 1298, 2013 y 2037, de julio a octubre de 2025; siete son tipo 03 y una tipo 01. Falta saber si el DTE original está en `account_move.doc_json` o si se aceptan como pendiente.

**Pospuesto por decisión (2026-12-21):** las pruebas que requieren emitir, invalidar o corregir facturas en el piloto, hasta que lo haga un usuario de facturación.

### Evidencia de la fase 2 (adelantada)

| Fecha | Qué | Resultado |
|---|---|---|
| 2026-12-21 | Módulo para Odoo 18 (`modulo_odoo/18.0/boveda_fiscal`) | Tres cambios respecto al de Odoo 19: versión del manifiesto, lectura de la versión del módulo (`get_manifest` en vez de `Manifest`) y `groups_id` en vez de `group_ids`; sin la migración de la 19. Instalado en un Odoo 18.0 limpio (imagen oficial) con `account`: 40 de 40 pruebas aprobadas. Las de `sv_fe` se omitieron porque no hay `sv_fe` 18 en esa base |
| 2026-12-28 | Módulo para Odoo 18 con el `sv_fe` de Biggest (segundo cliente), copiado a su repositorio como `boveda_fiscal/` | 47 de 47 pruebas aprobadas en una base vacía, incluidas las 7 de `sv_fe` con Hacienda simulada. Mismos campos que IPCOM; el PDF queda solo en `pdf_report`. Para instalar `sv_fe` desde cero hubo que separar una vista en una copia temporal (`docfiscal_move_form_compras_campos` se carga antes que los campos que usa); su repositorio no se cambió. Módulo instalado en su Odoo el mismo día; conteo en seco en la evidencia de la fase 0 |
| 2026-12-28 | Primera descarga de Biggest, limitada a 20 archivos (corrida 10) | 7 documentos (3 invalidados) y 20 archivos, 569 KB, en `biggest/2026/11/01/`; 0 errores y 0 anomalías; paró por `limite_de_archivos`. SHA-256 de los 20 correctos; códigos y sellos de los JSON revisados. El piloto sigue con 1204 documentos y 2446 archivos |
