# boveda_sync: respaldo de documentos fiscales de Odoo a la bóveda S3

Corre en la EC2 de cada cliente. Lee de Odoo los adjuntos JSON y PDF de `account.move`. Por cada asiento y tipo toma **solo el último generado**, y lo sube a:

```
s3://<bucket>/<cliente>/<año>/<mes>/<json|pdf>/<nombre del documento>
```

Cada objeto lleva en sus metadatos el SHA-256, los ids de Odoo, el nombre del asiento y la fecha. S3 además valida el SHA-256 al recibir el archivo.

## Archivos

| Archivo | Para qué |
|---|---|
| `boveda_sync.py` | El script |
| `config.ejemplo.ini` | Configuración de un cliente (copiar a `/etc/boveda-fiscal/config.ini`) |
| `requirements.txt` | boto3, psycopg2 y tzdata |
| `systemd/` | Servicio y timer cada hora (`--modo auto`: histórico por lotes dentro de la ventana y después incremental), archivo de contraseña y token, y cron de verificación semanal |
| `GUIA_BUCKET_script.md` | Bucket para este script (política entre cuentas y un rol por cliente) |
| `GUIA_BUCKET.md` | Bucket para la API central (`api_central/`) |
| `politicas/` | JSON de políticas y generador de la política del bucket para todos los clientes |
| `FASES.md` | Fases del proyecto, pruebas de cada una (sin S3, con S3 simulado y con bucket de prueba) y cuándo contratar S3 |

## Cómo decide qué subir

1. Busca en `ir_attachment` con `res_model = 'account.move'`. Considera JSON el adjunto cuyo mimetype contiene "json" o cuyo nombre termina en `.json`, y PDF el que tiene mimetype `application/pdf` o nombre terminado en `.pdf`.
2. Por defecto solo toma asientos `posted` y solo adjuntos "normales" (los que van en el chatter o el correo, con `res_field` nulo).
3. Por cada asiento y tipo se queda con el más reciente (`create_date` DESC y, si empatan, `id` DESC). Los reenvíos anteriores se ignoran.
4. Lee el contenido del filestore (`store_fname`) o de `db_datas` si no está en disco. Lo compara con el `checksum` (SHA-1) que guarda Odoo, y si no coincide lo deja anotado en el reporte.
5. Idempotencia:
   - Si el último adjunto es el mismo que ya se subió, no se lee ni se sube.
   - Si es un adjunto nuevo pero con el mismo contenido (un reenvío idéntico), tampoco se sube.
   - Si el contenido cambió, se sube a la misma ruta como **versión nueva**. Object Lock conserva también la anterior.
   - Si no hay estado local pero el objeto ya está en S3 con el mismo SHA-256, no se sube.
6. Si dos asientos distintos tienen un adjunto con el mismo nombre en el mismo mes, el segundo se guarda como `nombre__m<id del asiento>.json` para no pisar al primero.

## Modos

```bash
python boveda_sync.py --config config.ini --modo diagnostico      # solo mira Odoo, no lee archivos ni toca S3
python boveda_sync.py --config config.ini --modo historico [--dry-run] [--limite N] [topes]
python boveda_sync.py --config config.ini --modo incremental [--dry-run]
python boveda_sync.py --config config.ini --modo auto             # lo que corre el timer
python boveda_sync.py --config config.ini --modo verificar [--sin-s3]
python boveda_sync.py --config config.ini --modo estado           # progreso en JSON, sin tocar Odoo ni S3
```

- **historico**: carga completa **por lotes** (ver la sección siguiente). Cada corrida avanza un cursor por id de asiento y se detiene limpiamente al cerrarse la ventana horaria o al llegar a un tope. La siguiente corrida sigue donde quedó. Cuando no queda nada, el histórico se marca completo y fija la marca de agua del incremental.
- **incremental**: revisa solo los asientos con adjuntos creados o modificados, o asientos modificados (por ejemplo, recién publicados), desde la última corrida completa menos 48 h de traslape. También reintenta cada vez los documentos que fallaron antes (tabla `errores_pendientes`), así que un archivo que falta ya no congela la marca de agua.
- **auto**: si el histórico no está completo (o nunca se hizo), corre un lote del histórico; si ya está completo, corre el incremental. Una instalación que ya tenía marca de agua de la versión 1.0 pasa directo al incremental.
- **verificar**: compara el último documento de cada asiento en Odoo contra lo respaldado. Reporta los que faltan, los que tienen un adjunto más nuevo que no se ha subido y, si el rol puede leer, revisa en S3 que cada objeto exista con el mismo SHA-256. Mientras el histórico está en curso, es normal que reporte faltantes.
- **estado**: imprime el mismo JSON que `progreso.json` (ver abajo). No toma el candado, se puede consultar mientras corre un lote.
- `--dry-run`: lee los archivos, calcula los hashes y arma las rutas, pero no sube nada ni cambia el estado. `--revalidar` vuelve a leer y a calcular el hash de todo.
- `--limite N`: prueba con los N primeros documentos. No usa ni mueve el cursor del histórico, y no espera la ventana.

## Carga histórica por lotes (clientes grandes)

Pensado para el cliente de 130 mil facturas: la primera carga se reparte en varias noches sin cargar la instancia de día.

**Cómo funciona una noche**

1. El timer lanza `--modo auto` cada hora. Fuera de la ventana sale al instante ("Fuera de la ventana… próxima apertura…").
2. La primera corrida dentro de la ventana trabaja hasta la hora de cierre. Mientras sigue activa, systemd no lanza otra.
3. Lee Odoo en páginas de `tamano_pagina` documentos ordenados por id de asiento, cada página en una transacción corta (no deja una transacción abierta toda la noche en la base de Odoo).
4. Sube con `hilos` subidas en paralelo (4 por defecto). Los archivos de `multipart_umbral_mb` o más se suben por partes leyendo del disco, cada parte con su SHA-256 validado por S3.
5. Antes de empezar cada asiento revisa la ventana y los topes. Si se acabó el tiempo, termina lo que ya estaba subiendo (el JSON y el PDF de un asiento van siempre juntos), guarda el cursor y sale con código 0. El cursor también se guarda cada 30 segundos, así que un corte de luz solo repite unos pocos documentos (y esos se omiten por idempotencia).
6. La noche siguiente continúa desde el cursor. Al llegar al final reintenta una vez los documentos que fallaron; los que sigan fallando quedan en `errores_pendientes` y los reintenta el incremental en cada corrida.
7. El histórico queda **completo** y la marca de agua se fija en la hora en que **empezó** la carga (la primera noche). Así el incremental, con su traslape de 48 h, revisa todo lo que cambió durante las noches que duró.

`systemctl stop boveda-fiscal.service` (SIGTERM) también para limpio: termina lo que está en curso y guarda el avance.

**Ventana y topes** (sección `[lotes]` del `.ini`):

| Clave | Por defecto | Qué hace |
|---|---|---|
| `ventana_inicio`, `ventana_fin` | `22:00`, `05:00` | Ventana diaria HH:MM. Si fin < inicio cruza la medianoche. Vacías = sin ventana. |
| `zona_horaria` | `America/El_Salvador` | Zona de la ventana. |
| `ventana_aplica_a` | `historico` | `historico`: el incremental corre a cualquier hora. `todos`: también el incremental respeta ventana y topes. |
| `max_docs`, `max_mb`, `max_minutos` | 0 (sin tope) | Topes por corrida. Ej.: la primera noche `max_docs = 5000` para medir. |
| `hilos` | 4 | Subidas en paralelo (1 a 16). |
| `tamano_pagina` | 500 | Documentos por consulta a Postgres. |
| `multipart_umbral_mb`, `multipart_parte_mb` | 16, 8 | Desde qué tamaño se sube por partes, y tamaño de cada parte (mínimo 5). |
| `pausado` | false | Pausa sin desactivar el timer. |

Las mismas opciones existen en línea de comandos y ganan sobre todo lo demás: `--ventana 22:00-05:00`, `--zona-horaria`, `--max-docs`, `--max-mb`, `--max-minutos`, `--hilos`, `--ignorar-ventana` (correr ya, aunque esté fuera de la ventana o en pausa; los topes sí aplican) y `--reiniciar-historico` (empezar una carga completa nueva desde el primer asiento).

**Programación desde la API** (sección `[programacion]`). Orden de prioridad: `.ini` < API < línea de comandos.

- `url`: al inicio de cada corrida se hace `GET` con `Authorization: Bearer $BOVEDA_API_TOKEN`. La respuesta es un JSON con cualquiera de las claves de `[lotes]` (también puede venir dentro de `{"programacion": {...}}`):
  ```json
  {"ventana_inicio": "22:00", "ventana_fin": "05:00", "zona_horaria": "America/El_Salvador",
   "max_docs": 40000, "hilos": 4, "pausado": false}
  ```
  Claves desconocidas se ignoran con un aviso. Si la respuesta no es válida se usa el `.ini`. Si la API no responde se usa la última respuesta buena, guardada en `programacion.json`.
- Sin API, se puede escribir ese mismo `programacion.json` a mano (o por SSM) para cambiar la ventana sin tocar el `.ini`.
- `progreso_url`: al final de cada corrida se envía por `POST` el JSON de progreso.

**Progreso** (`/var/lib/boveda-fiscal/progreso.json`, `--modo estado` y el POST). Se actualiza al final de cada corrida y cada 30 s mientras corre:

```json
{
  "cliente": "cliente01", "fase": "historico_en_curso", "corriendo": false,
  "historico": {"estado": "en_curso", "cursor": 61234, "lotes": 2, "iniciado_en": "...",
                "total_inicial": 261000, "pendientes_documentos": 140500,
                "pendientes_bytes_estimados": 1503238553, "subidos": 120500, "porcentaje": 46.17},
  "errores_pendientes": 1, "marca_agua": null,
  "ultimo_lote": {"detenido_por": "fin_de_ventana", "conteos": {"subidos": 60250, "...": 0}},
  "programacion": {"ventana_inicio": "22:00", "ventana_fin": "05:00", "...": "...", "origen": "api"},
  "ventana": {"dentro_ahora": false, "proxima_apertura": "2026-12-16T22:00:00-06:00"}
}
```

`fase` es `sin_iniciar`, `historico_en_curso` o `incremental`. `detenido_por` puede ser `fin_de_ventana`, `max_docs`, `max_mb`, `max_minutos`, `senal_de_parada`, `fuera_de_ventana`, `pausado` o `null` (terminó todo lo pendiente). `pendientes_bytes_estimados` sale de `file_size` de Odoo.

**Cuánto tarda.** Depende del disco y de la red de la EC2; mídalo la primera noche con `max_docs` y revise `bytes_subidos` y la duración en el resumen. Como referencia, 260 mil archivos (130 mil facturas × JSON y PDF) a 20 archivos por segundo son unas 3,6 horas, una sola noche de 7 horas; a 5 por segundo, unas 2 noches.

**Bitácora y reportes** (en `/var/log/boveda-fiscal` y `/var/lib/boveda-fiscal/reportes`):
- `boveda_sync.log`
- Un CSV por corrida, con una fila por documento: acción, ruta S3, SHA-256, tamaño y VersionId.
- Un `_resumen.json` con conteos y el SHA-256 del CSV.

Fuera de dry-run, el CSV y el resumen también se suben a `s3://<bucket>/<cliente>/_bitacora/<año>/`, que queda bloqueado igual que los documentos.

Códigos de salida: `0` ok (también cuando un lote se detuvo por la ventana o un tope, o no había nada que hacer), `2` hubo errores (revisar el CSV), `3` configuración, `4` ya había otra corrida en curso.

## Instalación en la EC2 de un cliente

```bash
# 1) Código y dependencias (Python 3.9 o superior)
sudo mkdir -p /opt/boveda-fiscal /etc/boveda-fiscal /var/lib/boveda-fiscal /var/log/boveda-fiscal
sudo cp boveda_sync.py requirements.txt /opt/boveda-fiscal/
sudo python3 -m venv /opt/boveda-fiscal/venv
sudo /opt/boveda-fiscal/venv/bin/pip install -r /opt/boveda-fiscal/requirements.txt

# 2) Dónde está el filestore (volumen montado en /var/lib/odoo del contenedor de Odoo)
docker ps --format '{{.Names}}  {{.Image}}'
docker inspect <contenedor_odoo> --format '{{range .Mounts}}{{.Source}} -> {{.Destination}}{{println}}{{end}}'
#   filestore_dir = <Source del montaje /var/lib/odoo>/filestore/<nombre_de_la_base>
sudo ls <ese_path> | head      # deben verse carpetas de 2 caracteres (00, 0a, ff...)

# 3) Acceso a Postgres desde el host. Lo más estable es publicar el puerto solo en localhost
#    en el docker-compose del contenedor de BD:   ports: ["127.0.0.1:5432:5432"]
#    (alternativa temporal: la IP del contenedor, pero cambia si se recrea)
docker inspect <contenedor_db> --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}'

# 4) Usuario de solo lectura en Postgres (recomendado en vez de usar el usuario de Odoo)
docker exec -it <contenedor_db> psql -U odoo -d <base> -c "
  CREATE ROLE boveda_lector LOGIN PASSWORD 'CAMBIAR';
  GRANT CONNECT ON DATABASE \"<base>\" TO boveda_lector;
  GRANT USAGE ON SCHEMA public TO boveda_lector;
  GRANT SELECT ON ir_attachment, account_move TO boveda_lector;"

# 5) Configuración
sudo cp config.ejemplo.ini /etc/boveda-fiscal/config.ini
sudo cp systemd/boveda-fiscal.env /etc/boveda-fiscal/
sudo chmod 600 /etc/boveda-fiscal/*
sudo nano /etc/boveda-fiscal/config.ini /etc/boveda-fiscal/boveda-fiscal.env
```

El script corre como root porque el filestore del volumen Docker pertenece al usuario de Odoo (uid 101). El servicio systemd lo limita: todo el disco queda de solo lectura salvo sus carpetas de estado y bitácora.

## Prueba con UN cliente (orden recomendado)

Haga las pruebas contra el **bucket de prueba** en GOVERNANCE con 1 día de retención (ver `GUIA_BUCKET_script.md`), no contra el bucket real.

```bash
cd /opt/boveda-fiscal && set -a && . /etc/boveda-fiscal/boveda-fiscal.env && set +a
PY=/opt/boveda-fiscal/venv/bin/python; CFG=/etc/boveda-fiscal/config.ini

# a) ¿Qué hay en Odoo? Muestra columnas detectadas, adjuntos por mimetype/extensión/res_field,
#    cuántos documentos se respaldarían y 10 ejemplos. NO lee archivos ni toca S3.
sudo -E $PY boveda_sync.py --config $CFG --modo diagnostico

# b) Dry-run corto: lee 20 archivos del filestore, calcula hashes y rutas. No sube nada.
sudo -E $PY boveda_sync.py --config $CFG --modo historico --dry-run --limite 20 -v
#    Revise el CSV en /var/lib/boveda-fiscal/reportes/*_dryrun_*.csv: rutas, nombres, año/mes.

# c) Dry-run completo: confirma que TODOS los archivos existen en el filestore (errores = 0)
#    y da el volumen total ("bytes_subidos" en el resumen).
sudo -E $PY boveda_sync.py --config $CFG --modo historico --dry-run

# d) Subida real pequeña, y revisar en S3
sudo -E $PY boveda_sync.py --config $CFG --modo historico --limite 20
aws s3 ls s3://<bucket-prueba>/<cliente>/ --recursive | head
aws s3api head-object --bucket <bucket-prueba> --key <una ruta del CSV>   # ver Metadata.sha256 y ObjectLock*

# e) Repetir el mismo comando: todo debe salir como "omitido_sin_cambio" (idempotencia)
sudo -E $PY boveda_sync.py --config $CFG --modo historico --limite 20

# f) Histórico: un primer lote acotado para medir (de día, a mano) ...
sudo -E $PY boveda_sync.py --config $CFG --modo historico --ignorar-ventana --max-docs 2000
sudo -E $PY boveda_sync.py --config $CFG --modo estado
#    ... y el resto lo hace el timer del paso g, noche a noche dentro de la ventana.
#    En un cliente pequeño se puede hacer todo de una vez:  --modo historico --ignorar-ventana
#    Al terminar (fase "incremental" en --modo estado):
sudo -E $PY boveda_sync.py --config $CFG --modo verificar

# g) Activar el timer (cada hora: lotes del histórico dentro de la ventana, luego incremental)
sudo cp systemd/boveda-fiscal.service systemd/boveda-fiscal.timer /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now boveda-fiscal.timer
sudo systemctl start boveda-fiscal.service && journalctl -u boveda-fiscal.service -n 50
sudo cp systemd/verificacion-semanal.cron /etc/cron.d/boveda-fiscal-verificacion
```

Cuando todo esté bien en el bucket de prueba, cambie `bucket` en el `.ini` al bucket real. Borre `/var/lib/boveda-fiscal/estado.sqlite3` (o use `--reiniciar-historico`) para que el histórico suba todo de nuevo al bucket real, y repita los pasos f y g.

## Supuestos sobre Odoo (versión desconocida)

El script **detecta** las columnas al arrancar y se adapta, pero conviene confirmar con `--modo diagnostico`:

| Supuesto | Qué pasa si no se cumple |
|---|---|
| Odoo 13 o superior (tabla `account_move`). | En Odoo 12 o anterior las facturas están en `account_invoice`, y el script se detiene con un mensaje. Habría que cambiar `res_model` y la tabla del JOIN. |
| Año y mes salen de `invoice_date` (si existe y no está vacía) o, si no, de `date` (fecha contable). | Siempre existe `date`. |
| El tipo de asiento está en `move_type` (v14+) o en `type` (v13). | Solo se usa para el filtro opcional `tipos_movimiento` y para los metadatos. |
| Los JSON/PDF son adjuntos normales del asiento, con `res_field` nulo. | Si el JSON del DTE estuviera en un campo binario del módulo de localización, aparece en el diagnóstico con su `res_field`. En ese caso active `incluir_adjuntos_de_campo = true`. |
| JSON = mimetype con "json" o nombre `.json`; PDF = `application/pdf` o nombre `.pdf`. | Otros adjuntos (XML, imágenes) se ignoran. |
| "Más reciente" = mayor `create_date`, y si empatan, mayor `id`. | |
| `store_fname` es relativo a `filestore/<base>` y `checksum` es el SHA-1 del contenido (así es desde Odoo 9 o 10). | Si `checksum` no existe, simplemente no se valida. |
| Una sola base de Odoo por EC2. | Si hay varias bases, use un `.ini` y un servicio por base, con códigos de cliente distintos. |

## Probado

Versión 1.0: se probó con PostgreSQL 16 y una tabla simulada con la estructura de Odoo 17, contra un S3 simulado (moto) con Object Lock: reenvíos (se toma el último), borrador excluido, adjunto de campo excluido, contenido en `db_datas`, archivo faltante, choque de nombres entre asientos, reenvío idéntico, incremental con un documento nuevo, pérdida del estado local y `verificar`.

Versión 1.1 (lotes), mismo entorno con 1.200 asientos (2.376 documentos, uno de 12 MB y uno con el archivo faltante), simulando la hora con un reloj de prueba:
- Fuera de la ventana: sale al instante con código 0 y la próxima apertura.
- Tope `--max-docs 500`: corta en un límite de asiento y guarda el cursor.
- Cierre de ventana a mitad del lote (empezando a las 04:59:59): para limpio y el siguiente sigue desde ese asiento.
- `SIGTERM` a mitad del lote: termina lo que estaba subiendo, guarda el cursor y sale con 0.
- Programación desde una API simulada (con token), con la API caída (usa la copia local), en pausa, y POST del progreso.
- Siete lotes en "noches" sucesivas hasta completar: 2.375 objetos, ninguno subido dos veces (una versión por llave), el archivo faltante quedó en `errores_pendientes`, se marcó completo y `auto` pasó a incremental.
- El archivo grande subió por partes y su SHA-256 en S3 coincide.
- Incremental: subió un asiento nuevo y el archivo que antes faltaba (ya reparado), y limpió el error. `verificar` quedó en cero diferencias.
- Estado local perdido: el histórico completo detectó los 2.378 documentos en S3 y no re-subió ninguno.
- `--dry-run` y `--limite` siguen igual.

**No** se probó contra un Odoo real ni contra AWS real, ni la velocidad real de subida.

