# API central de la Bóveda Fiscal (fases 1 y 3A)

Jala los JSON y PDF de los DTE de cada Odoo a través del módulo `boveda_fiscal` (contrato v1), los verifica, los
guarda en disco local o en S3 y los indexa en Postgres. Spring Boot 4.2, Java 25, Postgres con Flyway.

- **Ruta de cada archivo:** `cliente/año/mes/tipo_dte/codigo-generacion.{json,pdf}`, con
  `codigo-generacion.invalidacion.{json,pdf}` para los de invalidación. Si llega un PDF corregido, el anterior queda
  en `_versiones/codigo-generacion.<sha256 corto>.pdf`.
- **Qué baja:** solo lo que falta. Un archivo cuyo SHA-1 coincide con lo ya guardado no se descarga.
- **Cómo verifica:** comprueba SHA-1 y tamaño contra lo que anuncia Odoo, y que los PDF lo sean. Lo que no cuadra
  queda como anomalía y la corrida sigue.
- **Cuidado con Odoo:**
  - Hace una petición a la vez por cliente, a un ritmo máximo.
  - Si Odoo tarda o pide esperar (429/503), el ritmo baja solo.
  - Nunca corren dos sincronizaciones del mismo cliente a la vez: hay un candado en Postgres.
- **Reanudable:** el avance se anota cada 5 segundos y al parar. Una corrida cortada sigue donde quedó, sin duplicar.

## Ambiente de pruebas en una PC

Necesita Docker y `docker-compose` (o `docker compose`), y un Odoo con el módulo `boveda_fiscal` instalado, por
ejemplo la copia de prueba de IPCOM. No hace falta instalar Java ni Maven.

1. En ese Odoo, abra **Ajustes > Bóveda Fiscal > Generar llave nueva** y copie la llave.
2. Prepare la configuración:
   ```bash
   cd api_central
   cp .env.ejemplo .env
   mkdir -p datos
   ```
   En `.env`, llene `BOVEDA_ODOO_URL` (la misma dirección que usa en el navegador, por ejemplo
   `http://localhost:8069`), `BOVEDA_LLAVE` y `BOVEDA_ADMIN_TOKEN` (`openssl rand -base64 32`).
3. Arranque:
   ```bash
   docker-compose up --build -d
   docker-compose logs -f api
   ```
   La primera vez tarda unos minutos, porque compila. Al arrancar baja hasta `BOVEDA_MAX_ARCHIVOS` archivos (20 por
   defecto) y para. La bitácora termina con una línea como esta:
   ```
   Corrida 1 (piloto, inicial): DETENIDA por limite_de_archivos. Documentos 9, descargados 20 (133 KB) ...
   ```
4. Revise `datos/almacen/piloto/`.
5. Para bajar otros tantos, reinicie: `docker-compose restart api`. Cada arranque sigue donde quedó el anterior.
   Cuando termina la carga inicial, los arranques siguientes hacen un incremental.

**Para cambiar la cantidad de archivos,** edite `BOVEDA_MAX_ARCHIVOS` en `.env` y aplíquelo con
`docker-compose up -d` (con `restart` no se toma el cambio). Use 0 para bajar todo. También puede darse en cada
corrida manual con `max_archivos`.

**El ritmo:** fuera de la ventana nocturna (22:00 a 05:00, hora de El Salvador), una corrida manual o de arranque
usa la mitad de `BOVEDA_RITMO`. Con el valor por defecto son 1,5 archivos por segundo.

**Para empezar de cero:** `docker-compose down -v && rm -rf datos/almacen`. Esto borra el índice y los archivos.

El contenedor de la API usa la red de la PC (`network_mode: host`), así que llega a un Odoo publicado solo en
`127.0.0.1`. La API escucha en `127.0.0.1:8080` y el Postgres del índice en `127.0.0.1:55432`; ambos puertos se
cambian en `.env`. Para revisar el índice:

```bash
docker-compose exec db psql -U boveda -d boveda -c "select estado, count(*) from documento group by 1"
```

## Administración

Todas las rutas exigen `Authorization: Bearer $BOVEDA_ADMIN_TOKEN`.

```bash
T="Authorization: Bearer $(grep ^BOVEDA_ADMIN_TOKEN .env | cut -d= -f2)"
A=http://127.0.0.1:8080/api/admin

curl -H "$T" $A/clientes                                      # clientes, checkpoint y totales del índice
curl -H "$T" -X POST -H 'Content-Type: application/json' \
     -d '{"modo": "inicial", "max_archivos": 50}' $A/clientes/piloto/sincronizaciones
curl -H "$T" $A/sincronizaciones/3                            # avance, contadores y anomalías
curl -H "$T" -X POST $A/sincronizaciones/3/pausar             # y /reanudar
curl -H "$T" "$A/clientes/piloto/documentos?numero_control=733"        # basta un pedazo del número, con o sin guiones
curl -H "$T" "$A/clientes/piloto/documentos?desde=2026-11-01&hasta=2026-11-30&pagina=1&limite=50"
curl -H "$T" -OJ $A/clientes/piloto/archivos/123              # descargar un archivo (id de la búsqueda)
curl -H "$T" $A/estado                                        # almacen: disco o s3://bucket
```

Las consultas son las mismas en pruebas y en producción: cada instalación lee de su propio almacén (disco o S3). Con S3,
un archivo que todavía no se copió al bucket responde 404.

| `modo` | Qué hace |
|---|---|
| `inicial` | Recorre todo desde el checkpoint. Al terminar, el cliente pasa a incremental |
| `incremental` | Lo modificado desde la última corrida completa (menos 48 h de traslape) y los adjuntos nuevos |
| `rango` | Documentos con fecha de emisión entre `desde` y `hasta` (AAAA-MM-DD) |
| `documento` | Uno, por `codigo_generacion` |
| `verificar` | Compara almacén, índice y Odoo, y reporta las diferencias. No descarga ni corrige nada |
| `copiar` | Solo con almacén S3: sube lo que está en disco y aún no tiene copia en el bucket. No habla con Odoo |
| `relaciones` | Vuelve a leer del almacén el JSON vigente de cada documento y rehace sus relaciones. No habla con Odoo |

Opciones de todos los modos, menos `verificar` y `relaciones`:
- `max_archivos`: descargas como máximo; 0 = sin límite. Si no se da, vale `BOVEDA_MAX_ARCHIVOS`.
- `en_seco: true`: solo lista y cuenta documentos, archivos y bytes, sin bajar ni escribir nada. Sirve para medir
  un cliente grande.

Una corrida termina en uno de estos estados:

| Estado | Qué significa |
|---|---|
| `TERMINADA` | Recorrió todo |
| `DETENIDA` | Paró por `limite_de_archivos`, `fin_de_ventana` o `apagado`. Se puede reanudar |
| `PAUSADA` | Alguien la pausó. Se puede reanudar |
| `FALLIDA` | Hubo un error; `error` dice cuál. Se puede reanudar |
| `INTERRUMPIDA` | El proceso murió con la corrida en curso. Se puede reanudar |

### Relaciones entre documentos

Al guardar el JSON de un DTE o de su evento de invalidación, la API anota con qué otros documentos se relaciona:

| `tipo` | De dónde sale |
|---|---|
| `documento_relacionado` | `documentoRelacionado` del DTE: una nota de crédito o débito y el documento que ajusta |
| `retencion` | Cada línea de un comprobante de retención (07) y el documento retenido |
| `reemplazo` | `codigoGeneracionR` del evento: la factura invalidada y la que la reemplaza |

Además, el código de generación del evento de invalidación queda en `documento.codigo_invalidacion`, y la factura
se encuentra buscando cualquiera de los dos códigos. Al buscar un documento, la respuesta trae `relaciones` (los
que cita su JSON, con `documento_id` null si el citado no está en la bóveda) y `relacionado_por` (los que lo citan a
él). La relación se resuelve al consultar, así que no importa en qué orden se guardaron los documentos.

Para lo guardado antes de esta versión, o si cambia la forma de leerlas, `{"modo": "relaciones"}` las rehace desde
el almacén en unos segundos.

### Verificar

```bash
curl -H "$T" -X POST -H 'Content-Type: application/json' \
     -d '{"modo": "verificar"}' $A/clientes/piloto/sincronizaciones
curl -H "$T" $A/sincronizaciones/4        # con el id que devolvió; trae "motivo", "contadores" y "diferencias"
```

Recalcula el SHA-256 de todos los archivos del cliente y recorre el listado completo de Odoo. Termina con uno de
estos motivos:

| `motivo` | Qué significa |
|---|---|
| `sin_diferencias` | Todo cuadra |
| `solo_pendientes` | Lo sincronizado cuadra, pero en Odoo hay documentos nuevos o cambiados que faltan por bajar |
| `con_diferencias` | Hay algo que revisar en `diferencias` |

| `tipo` de diferencia | Qué pasó |
|---|---|
| `archivo_ausente`, `sha256_distinto`, `archivo_ilegible` | El archivo del índice no está en el almacén, cambió o no se puede leer |
| `archivo_sin_indice` | Está en el almacén, pero no en el índice |
| `documento_faltante`, `archivo_faltante` | Odoo lo tiene y el índice no |
| `archivo_desactualizado`, `estado_distinto` | Odoo tiene otro archivo u otro estado |
| `documento_no_esta_en_odoo` | Está en el índice, pero Odoo ya no lo lista |
| `conteo_no_cuadra` | Los conteos por mes y estado de `/info` no son los del listado |

En los contadores, `explicadas` es lo que no se guardó a propósito (DTE de pruebas, sin código de generación) o ya
está en anomalías, y `anomalias_abiertas` es el total del cliente. La consulta muestra las primeras 200 diferencias;
la tabla `diferencia` guarda hasta 1000 por tipo, y los contadores llevan el total. Una verificación reanudada
empieza de cero.

Mientras corre, tiene el candado del cliente: no se puede sincronizar a la vez.

## Web

`docker-compose up --build -d` levanta también la web (carpeta `../web`, React) en http://127.0.0.1:8088. Se entra con
`BOVEDA_ADMIN_USUARIO` y `BOVEDA_ADMIN_CLAVE` y sirve para agregar empresas con su llave, definir el horario de cada una y buscar y descargar sus
documentos. Arriba indica si es la instalación de pruebas (disco) o la de producción (S3).

- La llave escrita en la web se guarda cifrada con `BOVEDA_CLAVE_MAESTRA` y ninguna ruta la devuelve.
- Lo que se edita en la web ya no lo pisa la configuración (`.env` o `clientes.yml`) al arrancar.
- La programación solo sincroniza las empresas con **Sincronizar automáticamente** activado, y además necesita
  `BOVEDA_PROGRAMACION_ACTIVA=true`.
- **Sincronizar** trae a mano la cantidad de archivos que se pida, de lo más antiguo que falte. La automática sigue desde
  ahí y no vuelve a descargarlos.
- Cada empresa puede tener un usuario (se crea en **Editar**) que solo consulta y descarga sus documentos.
- La sesión dura 8 horas y termina si se reinicia la API. Diez claves erradas bloquean ese usuario 5 minutos.
- No hay borrado de empresas: sus documentos se conservan.

Rutas nuevas: `POST /api/admin/clientes`, `PUT /api/admin/clientes/{codigo}` y `GET /api/admin/estado`.

## Guardar en S3

Con `BOVEDA_ALMACEN_TIPO=s3` los archivos van a un bucket con versiones y Object Lock. Cómo crearlo y conectarlo:
[GUIA_BUCKET.md](../GUIA_BUCKET.md).

- La ruta es la misma que en disco. Un PDF corregido no va a `_versiones/`: es otra versión de la misma llave.
- Cada archivo sube en una sola petición, con su SHA-256, que S3 comprueba. Lleva como metadatos el cliente, el código
  de generación y el SHA-256.
- La API nunca borra ni cambia una retención.
- El índice anota la versión de cada archivo **por bucket** (tabla `copia_s3`), así que el mismo índice sirve para el
  bucket de prueba y después para el definitivo.
- `copiar` recalcula el SHA-256 antes de subir; lo que no cuadra no se sube y queda como diferencia. Se puede cortar y
  repetir.

## Un segundo cliente en el ambiente de pruebas

Para probar otro Odoo sin quitar el piloto, agregue a `.env`:
```
BOVEDA_CLIENTE2=codigo-del-cliente
BOVEDA_CLIENTE2_NOMBRE=Nombre del cliente
BOVEDA_ODOO_URL2=https://odoo.cliente.com
BOVEDA_LLAVE2=la llave de Ajustes > Bóveda Fiscal de ese Odoo
```
y aplíquelo con `docker-compose rm -sf api && docker-compose up --build -d`. Sus archivos quedan en
`datos/almacen/<codigo-del-cliente>/`. El código es la primera carpeta del almacén y en S3 ya no se podrá cambiar:
use el definitivo. Mientras `BOVEDA_CLIENTE2` esté vacío, ese cliente no se registra.

## Producción

Sin el perfil `pruebas`, hay estas diferencias:
- **Clientes:** se registran desde `boveda.clientes` (ver el ejemplo en `application.yml`).
- **Programación nocturna:** cada 5 minutos lanza, dentro de la ventana de cada cliente, la continuación de la carga
  inicial o un incremental por noche.
- **Llaves de API:** se leen de la variable de entorno que nombra `llave-ref`. La base guarda solo ese nombre. En la
  fase 3 la variable se cambia por Secrets Manager.
- **Sin límite de archivos:** `max-archivos: 0`.

## Pruebas automáticas

Con JDK 25 y Docker: `./mvnw test`. Sin JDK, en Docker:

```bash
mkdir -p ~/.m2
docker run --rm -u "$(id -u):$(stat -c %g /var/run/docker.sock)" --network host \
  -v "$PWD":/app -w /app -v "$HOME/.m2":/var/maven/.m2 -e MAVEN_CONFIG=/var/maven/.m2 \
  -v /var/run/docker.sock:/var/run/docker.sock -e TESTCONTAINERS_RYUK_DISABLED=true \
  maven:3.9-eclipse-temurin-25 mvn -B -Duser.home=/var/maven test
```

`SincronizacionTest` corre las pruebas funcionales de la fase 1 de `Fases.md` contra un Postgres real
(Testcontainers) y un módulo de Odoo simulado (`ModuloFalso`):
- carga inicial;
- repetir sin descargar nada;
- límite de archivos;
- reenvío idéntico y PDF corregido;
- invalidación;
- anomalías;
- Odoo ocupado;
- llave incorrecta;
- candado;
- pausa y reanudación;
- proceso muerto;
- fin de ventana;
- en seco;
- por documento;
- verificar;
- relaciones (notas de crédito, invalidación con reemplazo y reconstrucción).
- API de administración.

`SincronizacionS3Test` repite las mismas pruebas contra un S3 simulado (moto), y `AlmacenS3Test` agrega las propias de
S3: bloqueo, versiones, copia, cortes de red y archivo grande.

**Falta, fuera de esta fase:** las pruebas con un bucket real (fase 3B), la programación semanal de `verificar` (fase 2) y el portal (fase 4).
