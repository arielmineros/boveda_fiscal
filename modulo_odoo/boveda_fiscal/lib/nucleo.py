"""Lógica de la Bóveda Fiscal que no depende de Odoo.

Este archivo es Python puro y se copia igual en la rama de cada versión de Odoo: no importar
`odoo` aquí ni usar sintaxis posterior a Python 3.7.
"""
import fnmatch
import glob
import hashlib
import hmac
import json
import re
import secrets
from datetime import datetime, timedelta, timezone
from decimal import Decimal

PROCESADO = 'PROCESADO'
INVALIDADO = 'INVALIDADO'

DTE_JSON = 'dte_json'
DTE_PDF = 'dte_pdf'
INVALIDACION_JSON = 'invalidacion_json'
INVALIDACION_PDF = 'invalidacion_pdf'
ROLES = (DTE_JSON, DTE_PDF, INVALIDACION_JSON, INVALIDACION_PDF)
ROLES_INVALIDACION = (INVALIDACION_JSON, INVALIDACION_PDF)

MIMETYPES = {'json': 'application/json', 'pdf': 'application/pdf'}

RUTA_ADJUNTO = '/boveda/v1/adjuntos/%s'
RUTA_EVENTO = '/boveda/v1/documentos/%s/invalidacion'

LIMITE_MAXIMO = 200
AMBIENTE_PRUEBAS = '00'
# El Salvador no tiene horario de verano
UTC_MENOS_LOCAL = timedelta(hours=6)


class ParametroInvalido(ValueError):
    """Un parámetro de la petición no es válido."""


# ---------------------------------------------------------------------- utilidades
def lista(texto):
    """'a, b' -> ('a', 'b'). Ignora los elementos vacíos."""
    return tuple(p.strip() for p in (texto or '').split(',') if p.strip())


def extension(rol):
    return rol.rsplit('_', 1)[-1]


def roles_de(estado):
    """Los de invalidación solo aplican a un documento INVALIDADO."""
    return ROLES if estado == INVALIDADO else tuple(r for r in ROLES if r not in ROLES_INVALIDACION)


def iso_utc(fecha):
    """Fecha y hora UTC sin zona (como la guarda Odoo) -> '2026-11-30T21:14:03Z'."""
    return fecha.strftime('%Y-%m-%dT%H:%M:%SZ') if fecha else None


def leer_fecha_hora(texto):
    """ISO 8601 -> datetime UTC sin zona. Sin zona se toma como UTC."""
    # un '+' sin codificar llega como espacio en la URL
    limpio = re.sub(r' (\d{2}:?\d{2})$', r'+\1', texto.strip())
    limpio = re.sub(r'[zZ]$', '+00:00', limpio)
    try:
        fecha = datetime.fromisoformat(limpio)
    except ValueError:
        raise ParametroInvalido("fecha inválida: %r (use ISO 8601, por ejemplo 2026-11-30T21:14:03Z)" % texto)
    if fecha.tzinfo:
        fecha = fecha.astimezone(timezone.utc).replace(tzinfo=None)
    return fecha


def leer_entero(nombre, texto, minimo, maximo=None):
    # 2147483647: los ids de Odoo son integer de Postgres
    maximo = maximo or 2147483647
    if not re.match(r'^[0-9]{1,10}$', texto or '') or not minimo <= int(texto) <= maximo:
        raise ParametroInvalido("%s debe ser un entero entre %s y %s" % (nombre, minimo, maximo))
    return int(texto)


# ---------------------------------------------------------------------- llaves de API
def nueva_llave():
    return secrets.token_urlsafe(32)


def hash_llave(llave):
    # la llave son 32 bytes aleatorios: no hace falta un hash lento como en una contraseña
    return hashlib.sha256(llave.encode()).hexdigest()


def llave_valida(cabecera, hashes):
    """`cabecera` es el valor de Authorization; `hashes`, los de las llaves aceptadas."""
    partes = (cabecera or '').split(None, 1)
    if len(partes) != 2 or partes[0].lower() != 'bearer':
        return False
    recibido = hash_llave(partes[1].strip())
    # sin cortar en la primera coincidencia, para que el tiempo no dependa de cuál es
    return any([hmac.compare_digest(recibido, h) for h in hashes if h])


# ---------------------------------------------------------------------- selección de adjuntos
class Regla:
    """Cómo se reconoce un rol: por campo binario (res_field) o, si es un adjunto normal, por nombre.
    Los adjuntos de un correo (los que traen `correo`, su fecha) tienen sus propios patrones.

    Los patrones son como los de la terminal (`*.pdf`) y aceptan {numero_control} y
    {codigo_generacion}. Sin el número en el patrón, cualquier PDF que alguien suba al chatter
    después (una orden de compra, un comprobante de pago) pasaría por ser el DTE."""

    def __init__(self, campos='', patrones='', correo='', texto=''):
        self.campos = lista(campos)
        self.patrones = lista(patrones)
        self.correo = lista(correo)
        # con una columna de texto como origen, el archivo no sale de un adjunto (ver adjunto_evento)
        self.activa = bool(self.campos or self.patrones or self.correo or texto)

    def reconoce(self, adjunto, valores):
        if adjunto['res_field']:
            return adjunto['res_field'] in self.campos
        nombre = (adjunto['nombre'] or '').strip().lower()
        patrones = self.correo if adjunto.get('correo') else self.patrones
        return any(fnmatch.fnmatchcase(nombre, p) for p in self._con_valores(patrones, valores))

    @staticmethod
    def _con_valores(patrones, valores):
        for patron in patrones:
            for clave, valor in valores.items():
                marca = '{%s}' % clave
                if marca in patron:
                    if not valor:
                        break
                    patron = patron.replace(marca, glob.escape(valor))
            else:
                yield patron.lower()


def fecha_contenido(adjunto):
    """Cuándo se guardó el contenido. Al reescribir un campo binario, Odoo reutiliza el mismo
    adjunto: cambian el checksum y write_date, pero no create_date."""
    if adjunto['res_field']:
        return adjunto['write_date'] or adjunto['create_date']
    return adjunto['create_date']


def elegir(adjuntos, regla, valores):
    """(último adjunto que cumple la regla o None, cuántos más viejos se descartan)."""
    candidatos = [a for a in adjuntos if regla.reconoce(a, valores)]
    if not candidatos:
        return None, 0
    ultimo = max(candidatos, key=lambda a: (fecha_contenido(a) or datetime.min, a['id']))
    return ultimo, len(candidatos) - 1


# ---------------------------------------------------------------------- evento de invalidación
def adjunto_evento(texto, agregados, campo):
    """El JSON de invalidación, con la forma de un adjunto, o None si no hay evento.

    sv_fe no lo guarda como archivo, sino en columnas de texto: el evento, su firma y su sello. El
    evento va tal cual, carácter por carácter; solo se le agregan al final las claves de `agregados`.
    Así el archivo prueba la invalidación por sí solo y sus bytes son siempre los mismos."""
    texto = (texto or '').strip()
    if not texto:
        return None
    if agregados and texto.endswith('}'):
        texto = '%s, %s' % (texto[:-1], json.dumps(agregados)[1:])
    contenido = texto.encode('utf-8')
    fecha = fecha_evento(contenido)
    return {
        'id': None, 'nombre': None, 'res_field': campo, 'contenido': contenido,
        'sha1': hashlib.sha1(contenido).hexdigest(), 'tamano': len(contenido),
        'create_date': fecha, 'write_date': fecha,
    }


def fecha_evento(contenido):
    """Hora UTC del evento, o None. La Normativa 2.0 cambió fecAnula/horAnula por fecEmi/horEmi."""
    try:
        identificacion = _seccion(json.loads(contenido.decode('utf-8')), 'identificacion')
    except (ValueError, AttributeError):
        return None
    for fecha, hora in (('fecAnula', 'horAnula'), ('fecEmi', 'horEmi')):
        try:
            local = datetime.strptime('%s %s' % (identificacion.get(fecha), identificacion.get(hora)), '%Y-%m-%d %H:%M:%S')
        except ValueError:
            continue
        return local + UTC_MENOS_LOCAL
    return None


# ---------------------------------------------------------------------- contenido del JSON
def _seccion(datos, clave):
    valor = datos.get(clave)
    return valor if isinstance(valor, dict) else {}


def codigo_en_json(datos, rol):
    """Código de generación del DTE al que se refiere el JSON."""
    # el evento de invalidación tiene su propio código en `identificacion`
    clave = 'documento' if rol == INVALIDACION_JSON else 'identificacion'
    return str(_seccion(datos, clave).get('codigoGeneracion') or '')


def receptor_en_json(datos):
    for clave in ('receptor', 'sujetoExcluido', 'donante'):
        seccion = _seccion(datos, clave)
        if seccion:
            return {
                'documento': seccion.get('numDocumento') or seccion.get('nit') or None,
                'nombre': seccion.get('nombre') or None,
            }
    return None


def fecha_en_json(datos):
    fecha = _seccion(datos, 'identificacion').get('fecEmi')
    try:
        return datetime.strptime(fecha, '%Y-%m-%d').strftime('%Y-%m-%d')
    except (TypeError, ValueError):
        return None


def sin_sello(datos):
    """El JSON trae el campo del sello, pero vacío: se generó antes de que Hacienda lo procesara."""
    claves = [k for k in ('selloRecepcion', 'selloRecibido') if k in datos]
    return bool(claves) and not any(datos[k] for k in claves)


# ---------------------------------------------------------------------- serialización
def armar_documento(fila, adjuntos, reglas, almacen, aceptar_pruebas=False):
    """Un elemento de /documentos. `fila['evento']` es lo que devuelve adjunto_evento.

    `almacen` da acceso al filestore: leer(adjunto) -> bytes o None si falta; existe(adjunto) -> bool.
    Un adjunto con anomalía no se entrega en `adjuntos`: queda solo en `anomalias`."""
    codigo = (fila['codigo_generacion'] or '').strip()
    control = (fila['numero_control'] or '').strip()
    valores = {'numero_control': control, 'codigo_generacion': codigo}
    entregados, anomalias, dte = [], [], None

    def anomalia(tipo, detalle, rol=None, adjunto=None):
        anomalias.append({
            'tipo': tipo, 'rol': rol, 'attachment_id': adjunto['id'] if adjunto else None, 'detalle': detalle,
        })

    if not codigo:
        anomalia('sin_codigo_generacion', "El documento no tiene código de generación")

    for rol in roles_de(fila['estado_dte']):
        if rol == INVALIDACION_JSON and fila['evento']:
            adjunto, descartados = fila['evento'], 0
        else:
            adjunto, descartados = elegir(adjuntos, reglas[rol], valores)
        if not adjunto:
            # no todas las localizaciones generan los de invalidación: solo faltan si están configurados
            if rol not in ROLES_INVALIDACION or reglas[rol].activa:
                anomalia('falta_adjunto', "Ningún adjunto del documento cumple la regla del rol", rol)
            continue
        if extension(rol) == 'json':
            contenido = adjunto['contenido'] if 'contenido' in adjunto else almacen.leer(adjunto)
            datos, problema = _revisar_json(contenido, adjunto, rol, codigo)
            if problema:
                anomalia(*problema, rol=rol, adjunto=adjunto)
                continue
            if rol == DTE_JSON:
                dte = datos
        elif not almacen.existe(adjunto):
            anomalia('archivo_faltante', "El archivo no está en el filestore", rol, adjunto)
            continue
        entregados.append({
            'rol': rol,
            'attachment_id': adjunto['id'],
            'ruta': RUTA_ADJUNTO % adjunto['id'] if adjunto['id'] else RUTA_EVENTO % fila['move_id'],
            'nombre': nombre_archivo(adjunto, rol, valores),
            'campo': adjunto['res_field'] or None,
            'sha1': adjunto['sha1'],
            'tamano': adjunto['tamano'],
            'creado': iso_utc(fecha_contenido(adjunto)),
            'descartados': descartados,
        })

    if dte and not aceptar_pruebas and _seccion(dte, 'identificacion').get('ambiente') == AMBIENTE_PRUEBAS:
        anomalia('ambiente_de_pruebas', "El DTE se emitió en el ambiente de pruebas de Hacienda (00)")
        entregados = []

    dte = dte or {}
    monto = fila['monto_total']
    return {
        'move_id': fila['move_id'],
        'move_name': fila['move_name'] or None,
        'codigo_generacion': codigo or None,
        'numero_control': control or None,
        'tipo_dte': fila['tipo_dte'] or _seccion(dte, 'identificacion').get('tipoDte') or None,
        'estado_dte': fila['estado_dte'],
        'fecha_emision': fecha_en_json(dte) or fila['fecha_emision'],
        'receptor': receptor_en_json(dte) or {
            'documento': fila['receptor_documento'] or None, 'nombre': fila['receptor_nombre'] or None,
        },
        'monto_total': None if monto is None else str(Decimal(monto).quantize(Decimal('0.01'))),
        'moneda': fila['moneda'],
        'write_date': iso_utc(fila['write_date']),
        'adjuntos': entregados,
        'anomalias': anomalias,
    }


def _revisar_json(contenido, adjunto, rol, codigo):
    """(datos, None) si el JSON es el oficial del documento, o (None, (tipo, detalle))."""
    if contenido is None:
        return None, ('archivo_faltante', "El archivo no está en el filestore")
    if adjunto['sha1'] and hashlib.sha1(contenido).hexdigest() != adjunto['sha1']:
        return None, ('sha1_no_coincide', "El contenido no coincide con el checksum de Odoo")
    try:
        datos = json.loads(contenido.decode('utf-8-sig'))
    except ValueError as e:
        return None, ('json_ilegible', "No es un JSON válido: %s" % e)
    if not isinstance(datos, dict):
        return None, ('json_ilegible', "El JSON no es un objeto")
    encontrado = codigo_en_json(datos, rol)
    if codigo and encontrado.upper() != codigo.upper():
        return None, ('codigo_generacion_distinto',
                      "El JSON es del documento %s" % (encontrado or "(sin código de generación)"))
    if sin_sello(datos):
        return None, ('json_sin_sello', "El JSON no incluye el sello de recepción de Hacienda")
    return datos, None


def nombre_archivo(adjunto, rol, valores):
    # en un campo binario, el nombre del adjunto es el del campo ("json_report")
    if adjunto['res_field'] or not adjunto['nombre']:
        base = valores['numero_control'] or valores['codigo_generacion'] or 'adjunto-%s' % adjunto['id']
        return '%s%s.%s' % (base, '.invalidacion' if rol in ROLES_INVALIDACION else '', extension(rol))
    return adjunto['nombre']
