"""Lectura de documentos y adjuntos: SQL de solo lectura más el filestore.

No usa el ORM para leer asientos ni adjuntos (ni campos calculados), solo para validar la
configuración contra los campos que existen. La decisión de qué se entrega está en nucleo.py."""
import os

from psycopg2 import sql

from .nucleo import (
    INVALIDACION_JSON, INVALIDACION_PDF, INVALIDADO, PROCESADO, ROLES, Regla, adjunto_evento, armar_documento, iso_utc,
    lista, roles_de,
)

PREFIJO = 'boveda_fiscal.'
ZONA = 'America/El_Salvador'
# solo el año, mes y día con forma de fecha; `identificacion` es la primera sección del DTE
FEC_EMI = r'"fecEmi"\s*:\s*"(\d{4}-\d{2}-\d{2})"'

TIPOS_TEXTO = ('char', 'text', 'selection')
TIPOS_FECHA = ('date', 'datetime')
# parámetro -> (tipos de campo aceptados, obligatorio)
CAMPOS = {
    'campo_estado': (TIPOS_TEXTO, True),
    'campo_codigo': (TIPOS_TEXTO, True),
    'campo_control': (TIPOS_TEXTO, False),
    'campo_tipo': (TIPOS_TEXTO, False),
    'campo_fecha': (TIPOS_FECHA, True),
    'campo_json': (TIPOS_TEXTO, False),
    'campo_evento': (TIPOS_TEXTO, False),
    'campo_evento_firma': (TIPOS_TEXTO, False),
    'campo_evento_sello': (TIPOS_TEXTO, False),
}
# lo que se agrega al JSON del evento -> parámetro con su columna
AGREGADOS_EVENTO = {'firmaElectronica': 'campo_evento_firma', 'selloRecibido': 'campo_evento_sello'}
PARAMETROS = tuple(CAMPOS) + (
    'valores_procesado', 'valores_invalidado', 'aceptar_pruebas', 'invalidacion_pdf_correo') + tuple(
    '%s_%s' % (rol, parte) for rol in ROLES for parte in ('campos', 'nombres'))


class ConfiguracionInvalida(Exception):
    """La configuración no corresponde a los campos de esta base."""


def leer_parametros(env):
    leer = env['ir.config_parameter'].sudo().get_param
    return {p: (leer(PREFIJO + p) or '').strip() for p in PARAMETROS}


class Boveda:

    def __init__(self, env):
        self.env = env
        self.cr = env.cr
        self.parametros = leer_parametros(env)
        self.tipos = self._validar()
        origenes = {
            INVALIDACION_JSON: {'texto': self.parametros['campo_evento']},
            INVALIDACION_PDF: {'correo': self.parametros['invalidacion_pdf_correo']},
        }
        self.reglas = {
            rol: Regla(self.parametros[rol + '_campos'], self.parametros[rol + '_nombres'], **origenes.get(rol, {}))
            for rol in ROLES}
        self.procesado = list(lista(self.parametros['valores_procesado']))
        self.invalidado = list(lista(self.parametros['valores_invalidado']))
        self.aceptar_pruebas = self.parametros['aceptar_pruebas'].lower() in ('1', 'true')

    def _validar(self):
        """Comprueba los campos configurados y devuelve {parámetro: tipo}. Sus nombres terminan en
        el SQL, así que solo se aceptan columnas reales de account.move."""
        campos = self.env['account.move']._fields
        errores, tipos = [], {}
        for parametro, (aceptados, obligatorio) in CAMPOS.items():
            nombre = self.parametros[parametro]
            if not nombre:
                if obligatorio:
                    errores.append("falta %s" % parametro)
                continue
            campo = campos.get(nombre)
            if campo is None:
                errores.append("%s: account.move no tiene el campo %r" % (parametro, nombre))
            elif not campo.store or campo.type not in aceptados:
                errores.append("%s: el campo %r debe estar guardado en la base y ser de tipo %s"
                               % (parametro, nombre, ', '.join(aceptados)))
            else:
                tipos[parametro] = campo.type
        for parametro in ('valores_procesado', 'valores_invalidado'):
            if not lista(self.parametros[parametro]):
                errores.append("falta %s" % parametro)
        for rol in ROLES:
            for nombre in lista(self.parametros[rol + '_campos']):
                campo = campos.get(nombre)
                if campo is None or campo.type != 'binary':
                    errores.append("%s_campos: account.move no tiene el campo binario %r" % (rol, nombre))
        if errores:
            raise ConfiguracionInvalida("; ".join(errores))
        return tipos

    # ------------------------------------------------------------------ SQL
    def _columna(self, parametro):
        nombre = self.parametros[parametro]
        return sql.SQL('m.{}').format(sql.Identifier(nombre)) if nombre else sql.SQL('NULL::varchar')

    def _fecha(self):
        """Fecha de emisión 'AAAA-MM-DD'. La misma expresión para el listado y para los conteos por
        mes, que así cuadran. Manda fecEmi del DTE: si se transmitió en un reintento, Hacienda la
        tiene con la fecha del reintento y no con la de confirmación."""
        fecha = self._columna('campo_fecha')
        if self.tipos['campo_fecha'] == 'datetime':
            fecha = sql.SQL("(({} AT TIME ZONE 'UTC') AT TIME ZONE {})").format(fecha, sql.Literal(ZONA))
        fecha = sql.SQL("to_char({}, 'YYYY-MM-DD')").format(fecha)
        if self.parametros['campo_json']:
            fecha = sql.SQL('COALESCE(substring({} from {}), {})').format(
                self._columna('campo_json'), sql.Literal(FEC_EMI), fecha)
        return fecha

    def _filas(self, donde, params, limite):
        self.cr.execute(sql.SQL("""
            SELECT m.id AS move_id, m.name AS move_name, m.write_date, m.amount_total AS monto_total,
                   {codigo} AS codigo_generacion, {control} AS numero_control, {tipo} AS tipo_dte,
                   CASE WHEN {estado} = ANY(%(invalidado)s) THEN {INVALIDADO} ELSE {PROCESADO} END AS estado_dte,
                   {fecha} AS fecha_emision, {evento}, {firma}, {sello},
                   p.vat AS receptor_documento, p.name AS receptor_nombre, c.name AS moneda
              FROM account_move m
              LEFT JOIN res_partner p ON p.id = m.partner_id
              LEFT JOIN res_currency c ON c.id = m.currency_id
             WHERE {estado} = ANY(%(permitidos)s) AND {donde}
             ORDER BY m.id
             LIMIT %(limite)s
        """).format(
            codigo=self._columna('campo_codigo'), control=self._columna('campo_control'),
            tipo=self._columna('campo_tipo'), estado=self._columna('campo_estado'), fecha=self._fecha(),
            evento=self._si_invalidado('campo_evento'), firma=self._si_invalidado('campo_evento_firma'),
            sello=self._si_invalidado('campo_evento_sello'),
            INVALIDADO=sql.Literal(INVALIDADO), PROCESADO=sql.Literal(PROCESADO), donde=donde,
        ), dict(params, invalidado=self.invalidado, permitidos=self.procesado + self.invalidado, limite=limite))
        filas = self.cr.dictfetchall()
        for fila in filas:
            agregados = {clave: fila.pop(p) for clave, p in AGREGADOS_EVENTO.items()}
            fila['evento'] = adjunto_evento(
                fila.pop('campo_evento'), {c: v for c, v in agregados.items() if self.parametros[AGREGADOS_EVENTO[c]]},
                self.parametros['campo_evento'])
        return filas

    def _si_invalidado(self, parametro):
        """La columna, solo si el documento está invalidado: mientras la invalidación está en cola (o si
        Hacienda la rechaza) ya hay un evento escrito, pero no vale."""
        return sql.SQL('CASE WHEN {} = ANY(%(invalidado)s) THEN {} END AS {}').format(
            self._columna('campo_estado'), self._columna(parametro), sql.Identifier(parametro))

    def _adjuntos(self, filas):
        """{id de asiento: adjuntos que podrían cumplir alguna regla}. Es lo único que se puede
        listar o descargar."""
        campos = sorted({c for regla in self.reglas.values() for c in regla.campos})
        self.cr.execute("""
            SELECT a.id, a.res_id AS move_id, a.name AS nombre, a.res_field, a.checksum AS sha1,
                   a.file_size AS tamano, a.store_fname, a.create_date, a.write_date
              FROM ir_attachment a
             WHERE a.res_model = 'account.move' AND a.type = 'binary'
               AND (a.res_field IS NULL OR a.res_field = ANY(%s)) AND a.res_id = ANY(%s)
        """, [campos, [f['move_id'] for f in filas]])
        por_asiento = {f['move_id']: [] for f in filas}
        for adjunto in self.cr.dictfetchall() + self._adjuntos_de_correo(filas):
            por_asiento[adjunto['move_id']].append(adjunto)
        return por_asiento

    def _adjuntos_de_correo(self, filas):
        """Adjuntos de los correos enviados después de invalidar cada documento. Cuelgan del mensaje
        (mail.message) y no del asiento.

        El correo de emisión y el de invalidación llevan el mismo asunto y los mismos nombres de
        archivo: solo se distinguen por la hora. Se compara la del mensaje y no la del adjunto, que
        es la de inicio de la transacción: si se invalida y se envía en la misma (desde el punto de
        venta), queda antes que el evento."""
        desde = {f['move_id']: f['evento']['create_date'] for f in filas if f['evento'] and f['evento']['create_date']}
        if not desde or not self.reglas[INVALIDACION_PDF].correo:
            return []
        self.cr.execute("""
            SELECT a.id, c.res_id AS move_id, a.name AS nombre, a.res_field, a.checksum AS sha1,
                   a.file_size AS tamano, a.store_fname, a.create_date, a.write_date, c.date AS correo
              FROM mail_message c
              JOIN ir_attachment a ON a.res_model = 'mail.message' AND a.res_id = c.id
             WHERE c.model = 'account.move' AND c.res_id = ANY(%s) AND a.type = 'binary' AND a.res_field IS NULL
        """, [list(desde)])
        return [a for a in self.cr.dictfetchall() if a['correo'] and a['correo'] >= desde[a['move_id']]]

    # ------------------------------------------------------------------ filestore
    def ruta(self, adjunto):
        """Ruta en disco, o None si el contenido está en la base (db_datas)."""
        return self.env['ir.attachment']._full_path(adjunto['store_fname']) if adjunto['store_fname'] else None

    def existe(self, adjunto):
        ruta = self.ruta(adjunto)
        if ruta:
            return os.path.isfile(ruta)
        self.cr.execute("SELECT db_datas IS NOT NULL FROM ir_attachment WHERE id = %s", [adjunto['id']])
        return bool(self.cr.fetchone()[0])

    def leer(self, adjunto):
        """Contenido del adjunto, o None si falta."""
        ruta = self.ruta(adjunto)
        if ruta:
            try:
                with open(ruta, 'rb') as archivo:
                    return archivo.read()
            except OSError:
                return None
        self.cr.execute("SELECT db_datas FROM ir_attachment WHERE id = %s", [adjunto['id']])
        datos = self.cr.fetchone()[0]
        return None if datos is None else bytes(datos)

    # ------------------------------------------------------------------ rutas
    def documentos(self, limite, despues_de_id=0, modificado_desde=None, adjunto_despues_de_id=None):
        """Una página. Con los dos filtros del incremental devuelve los documentos que cumplen
        cualquiera de los dos."""
        condiciones = []
        if modificado_desde is not None:
            condiciones.append(sql.SQL('m.write_date >= %(desde)s'))
        if adjunto_despues_de_id is not None:
            condiciones.append(sql.SQL("""m.id IN (
                SELECT res_id FROM ir_attachment
                 WHERE id > %(adjunto)s AND res_model = 'account.move' AND res_id IS NOT NULL)"""))
            if self.reglas[INVALIDACION_PDF].correo:
                # el correo sale después de que el asiento quedó invalidado, a veces reintentado horas más tarde
                condiciones.append(sql.SQL("""({} = ANY(%(invalidado)s) AND m.id IN (
                    SELECT c.res_id FROM ir_attachment a JOIN mail_message c ON c.id = a.res_id
                     WHERE a.id > %(adjunto)s AND a.res_model = 'mail.message' AND c.model = 'account.move'))"""
                ).format(self._columna('campo_estado')))
        donde = sql.SQL('m.id > %(despues)s')
        if condiciones:
            donde = sql.SQL('{} AND ({})').format(donde, sql.SQL(' OR ').join(condiciones))
        # uno de más, para saber si hay otra página
        filas = self._filas(donde, {
            'despues': despues_de_id, 'desde': modificado_desde, 'adjunto': adjunto_despues_de_id,
        }, limite + 1)
        hay_mas = len(filas) > limite
        filas = filas[:limite]

        adjuntos = self._adjuntos(filas) if filas else {}
        return {
            'documentos': [
                armar_documento(f, adjuntos[f['move_id']], self.reglas, self, self.aceptar_pruebas) for f in filas],
            'siguiente_despues_de_id': filas[-1]['move_id'] if hay_mas else None,
        }

    def _documento(self, move_id):
        """(fila, valores para los patrones) de un documento permitido, o (None, None)."""
        filas = self._filas(sql.SQL('m.id = %(id)s'), {'id': move_id}, 1)
        if not filas:
            return None, None
        return filas[0], {k: (filas[0][k] or '').strip() for k in ('numero_control', 'codigo_generacion')}

    def adjunto(self, attachment_id):
        """(adjunto, rol, valores) si es el JSON o PDF de un documento permitido; si no, None."""
        self.cr.execute("""
            SELECT COALESCE(c.res_id, a.res_id)
              FROM ir_attachment a
              LEFT JOIN mail_message c ON a.res_model = 'mail.message' AND c.id = a.res_id AND c.model = 'account.move'
             WHERE a.id = %s AND (a.res_model = 'account.move' OR c.id IS NOT NULL)
        """, [attachment_id])
        encontrado = self.cr.fetchone()
        fila, valores = self._documento(encontrado[0]) if encontrado else (None, None)
        if not fila:
            return None
        for adjunto in self._adjuntos([fila])[fila['move_id']]:
            if adjunto['id'] == attachment_id:
                for rol in roles_de(fila['estado_dte']):
                    if self.reglas[rol].reconoce(adjunto, valores):
                        return adjunto, rol, valores
        return None

    def evento(self, move_id):
        """(adjunto, rol, valores) del JSON de invalidación guardado en columnas, o None."""
        fila, valores = self._documento(move_id)
        return (fila['evento'], INVALIDACION_JSON, valores) if fila and fila['evento'] else None

    def conteos(self):
        estado = self._columna('campo_estado')
        normalizado = {v: PROCESADO for v in self.procesado}
        normalizado.update({v: INVALIDADO for v in self.invalidado})
        por_estado, otros = {PROCESADO: 0, INVALIDADO: 0}, {}
        self.cr.execute(sql.SQL(
            "SELECT {estado}, count(*) FROM account_move m WHERE {estado} IS NOT NULL GROUP BY 1 ORDER BY 1"
        ).format(estado=estado))
        for valor, cantidad in self.cr.fetchall():
            if valor in normalizado:
                por_estado[normalizado[valor]] += cantidad
            else:
                otros[valor] = cantidad

        permitidos = self.procesado + self.invalidado
        por_mes = {}
        self.cr.execute(sql.SQL(
            "SELECT left({fecha}, 7), {estado}, count(*) FROM account_move m WHERE {estado} = ANY(%s) "
            "GROUP BY 1, 2 ORDER BY 1"
        ).format(fecha=self._fecha(), estado=estado), [permitidos])
        for mes, valor, cantidad in self.cr.fetchall():
            conteo = por_mes.setdefault(mes or 'sin_fecha', {PROCESADO: 0, INVALIDADO: 0})
            conteo[normalizado[valor]] += cantidad

        self.cr.execute(sql.SQL(
            "SELECT e.id, e.name, count(*) FROM account_move m JOIN res_company e ON e.id = m.company_id "
            "WHERE {estado} = ANY(%s) GROUP BY 1, 2 ORDER BY 1").format(estado=estado), [permitidos])
        companias = [{'id': i, 'nombre': n, 'documentos': c} for i, n, c in self.cr.fetchall()]
        return {'por_estado': por_estado, 'otros_estados': otros, 'por_mes': por_mes, 'companias': companias}

    def marcas(self):
        """Desde dónde debe partir el incremental si la carga inicial empieza en este momento."""
        self.cr.execute("""
            SELECT now() AT TIME ZONE 'UTC', (SELECT max(id) FROM account_move), (SELECT max(id) FROM ir_attachment)
        """)
        hora, move_id, attachment_id = self.cr.fetchone()
        return {'hora': iso_utc(hora), 'ultimo_move_id': move_id or 0, 'ultimo_attachment_id': attachment_id or 0}
