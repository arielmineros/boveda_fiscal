# boveda_fiscal (Odoo 18)

Módulo de solo lectura con el que la API central de la Bóveda Fiscal lista los DTE procesados o
invalidados de un Odoo y descarga el JSON y el PDF que Odoo **ya generó**, incluidos los de la
invalidación. No hereda `account.move`, no genera documentos y no hace llamadas salientes. Al
desinstalarlo no queda nada.

Solo depende de `account`: la localización se describe en Ajustes, con valores iniciales para `sv_fe` (IPCOM).

## Instalar

1. Copiar `boveda_fiscal/` a la carpeta de addons, reiniciar Odoo e instalar el módulo.
2. En **Ajustes > Bóveda Fiscal**, revisar los campos y pulsar **Generar llave nueva**. La llave se muestra una
   sola vez; Odoo guarda solo su hash. Sin llave, todas las rutas responden 401.
3. En nginx, dejar pasar a `/boveda/` solo la IP de la API central:
   ```nginx
   location /boveda/ {
       allow 203.0.113.10;   # IP elástica de la API central
       deny all;
       proxy_pass http://odoo;
       proxy_set_header Host $host;
       proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
       proxy_set_header X-Forwarded-Proto $scheme;
   }
   ```
4. Comprobarlo en seco (solo listado), y luego bajando unos pocos:
   ```bash
   export BOVEDA_LLAVE=...
   python3 ../herramientas/probar_contrato.py https://odoo.cliente.com
   python3 ../herramientas/probar_contrato.py https://odoo.cliente.com --descargar 20 --carpeta ./prueba
   ```

Si la instancia tiene varias bases, hace falta `dbfilter` para que la dirección lleve a una sola.

**Rotar la llave:** generar una nueva (la actual pasa a ser la anterior y se sigue aceptando), cambiarla en la API
y pulsar **Retirar llave anterior**.

## Contrato v1

Las rutas son `GET` y exigen `Authorization: Bearer <llave>`.

### `/boveda/v1/info`
Versiones, configuración activa, `conteos` (por estado, por mes y estado, por compañía) y las marcas `hora`,
`ultimo_move_id` y `ultimo_attachment_id`, para fijar desde dónde parte el incremental al **empezar** la carga inicial.

### `/boveda/v1/documentos`
| Parámetro | Qué hace |
|---|---|
| `despues_de_id` | Cursor: documentos con id mayor. Por defecto 0 |
| `limite` | De 1 a 200. Por defecto 200 |
| `modificado_desde` | ISO 8601. Documentos modificados desde esa hora |
| `adjunto_despues_de_id` | Documentos con algún adjunto de id mayor, incluido el PDF del correo de invalidación |

Con los dos últimos a la vez salen los documentos que cumplen **cualquiera** de los dos, que es lo que necesita el
incremental. `siguiente_despues_de_id` es el cursor de la página siguiente, o `null` al terminar. Un parámetro
desconocido da 400, para que un filtro mal escrito no recorra toda la base.

Cada documento trae los campos del plan, más dos en cada elemento de `adjuntos`: `ruta`, de donde se descarga, y
`campo`, el campo de origen (`null` si es del chatter o de un correo). La API debe descargar siempre de `ruta`: el
JSON de invalidación no es un adjunto de Odoo y su `attachment_id` es `null`. `fecha_emision` y `receptor` salen del
propio DTE; si no hay JSON, de Odoo.

Un archivo con problemas no aparece en `adjuntos`, solo en `anomalias`:

| `tipo` | Qué pasó |
|---|---|
| `falta_adjunto` | Ningún archivo cumple la regla del rol. En los invalidados también se exigen los de invalidación, si están configurados |
| `archivo_faltante` | El adjunto existe, pero su archivo no está en el filestore |
| `json_ilegible`, `sha1_no_coincide` | El contenido está dañado |
| `codigo_generacion_distinto` | El JSON es de otro documento |
| `json_sin_sello` | El JSON se generó antes de que Hacienda sellara el DTE, o el evento de invalidación no tiene sello |
| `ambiente_de_pruebas` | DTE del ambiente 00. Se entrega solo si se activa en Ajustes |
| `sin_codigo_generacion` | El documento no tiene código de generación |

### `/boveda/v1/adjuntos/{id}`
El archivo, con `X-Odoo-Checksum-Sha1` y `Content-Length`. Responde 404 `no_encontrado` si el adjunto no es el JSON
ni el PDF de un documento permitido (aunque sea otro adjunto de la misma factura), y 404 `archivo_faltante` si no
está en disco.

### `/boveda/v1/documentos/{move_id}/invalidacion`
El JSON de invalidación, con las mismas cabeceras. Responde 404 `no_encontrado` si el documento no está INVALIDADO
o no tiene evento.

### Errores
JSON con `error` y `mensaje`: 400 `parametro_invalido`, 401 `no_autorizado`, 503 `configuracion_invalida` y 503
`ocupado` con `Retry-After` (una consulta pasó de 30 s: la API debe esperar y bajar el ritmo).

## Cómo se elige cada archivo

Un adjunto cumple un rol si vive en uno de los **campos binarios** configurados o si su **nombre** cumple el
patrón. El patrón lleva el número de control a propósito: con `*.pdf`, una orden de compra subida después al
chatter pasaría por ser el DTE. De los que cumplen, gana el más reciente y, si empatan, el de mayor id. En un campo
binario cuenta `write_date`, porque Odoo reescribe el mismo adjunto sin cambiar `create_date`.

### Los de invalidación

- **JSON.** `sv_fe` guarda el evento en columnas de texto, no en un archivo. El módulo entrega el texto de
  `reversion_json` sin tocarlo y le agrega al final `firmaElectronica` (`reversion_firmado`) y `selloRecibido`
  (`reversion_sello`), para que el archivo pruebe la invalidación por sí solo. Es el único archivo que no existe ya
  hecho en Odoo; con los mismos datos da siempre los mismos bytes.
- **PDF.** Es el del correo que `sv_fe` envía al invalidar, con la marca INVALIDADO. Ese correo lleva el mismo asunto
  y los mismos nombres de archivo que el de emisión, así que se distinguen por la hora: solo cuentan los correos
  posteriores a la hora del evento.

Mientras la invalidación está en cola, o si Hacienda la rechaza, no se entrega nada de esto.

## Lo que se encontró en IPCOM (`sv_fe`, rama 19.0)

| Pregunta del plan | Respuesta |
|---|---|
| Estado DTE | `dte_estado`: `PROCESADO`, `INVALIDADO`, `RECHAZADO`; intermedios `EN COLA`, `POR TRANSMITIR`, `ERROR` |
| Código, control y tipo | `uuid`, `control`, `fe_codigo` |
| JSON | Solo en el campo binario `json_report`. El adjunto se llama `json_report` y es `text/plain`, así que `boveda_sync.py` no lo reconoce |
| PDF | Dos veces, idéntico: campo `pdf_report` y chatter (`<control>.pdf`). Por eso `descartados` vale 1 sin que haya reenvíos |
| Reenvíos | `sv_fe` genera los archivos de la factura una sola vez. Cada correo genera los suyos, que cuelgan del mensaje (`mail.message`) y no de la factura; los de emisión se ignoran |
| Fecha de emisión | `fecEmi` es la fecha de **transmisión**, que puede ser de otro mes que `date_confirm` |
| Invalidación | El evento está en `reversion_json`, `reversion_firmado` y `reversion_sello`; el PDF, en el correo de invalidación |

Detalles del correo de invalidación de `sv_fe` que conviene conocer:
- Las plantillas del repositorio no traen adjuntos: hay que agregar los reportes "DTE ipcomla" y "DTE JSON" a
  `DTE-TMPL-01` en cada base. Sin el PDF ahí, el módulo reporta `falta_adjunto` en `invalidacion_pdf`.
- Su JSON es el del **DTE original**, no el evento: el reporte "DTE JSON" siempre usa `doc_json`. Por eso el módulo no
  lo toma de ahí.
- Usa la plantilla de emisión ("se ha emitido..."), no la de anulación `DTE-TMPL-01-R`.
- En donaciones (tipo 15) busca la plantilla `DTE_TEMPLATE_DONACION`, que el repositorio no crea: no sale correo ni
  PDF.

Quedan fuera las **notas de remisión (tipo 04)**: `sv_fe` las emite desde `stock.picking`, no desde `account.move`, y
no guarda sus archivos.

## Lo que se encontró en Biggest (`sv_fe`, Odoo 18)

Usa los mismos campos y valores que IPCOM, así que sirven los valores iniciales de Ajustes. En el código actual, el
reporte "DTE ipcomla" no se guarda como adjunto y el PDF queda solo en el campo `pdf_report` (`descartados` vale 0).
En los datos reales hay de los dos casos: el conteo del 2026-12-28 dio 12 269 adjuntos descartados en 32 378
documentos. El módulo elige bien en ambos. Las notas de remisión (04) también quedan fuera, por la misma razón.

## Estructura y otras versiones de Odoo

`lib/nucleo.py` es Python puro (selección, validación, serialización) y `lib/consultas.py` usa solo SQL y el
filestore: se copian igual en la rama de cada versión. Cambian `controllers/`, los Ajustes y el manifiesto.

Cada petición corre en una transacción `READ ONLY` de Postgres, con un usuario técnico inactivo, sin grupos y no
interno (no consume licencia de Enterprise).

## Pruebas

```bash
odoo -d <base de prueba> -i boveda_fiscal --test-tags boveda_fiscal --stop-after-init
```
`test_sv_fe.py` emite, sella e invalida facturas con `sv_fe` real, simulando solo a Hacienda; se omite si no está
instalado. Necesita también `sv_point_of_sale`, porque `sv_fe` usa `pos_order_ids` sin declarar la dependencia.

Para el volumen, `../herramientas/generar_volumen.py` crea DTE simulados en una base de prueba.
