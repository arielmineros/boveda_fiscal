"""Rutas de solo lectura de la Bóveda Fiscal (contrato v1). Es la parte que cambia por versión de Odoo."""
import functools
import logging
import os

import psycopg2

import odoo.modules.module
from odoo import http, release
from odoo.http import request
from odoo.modules.module import get_manifest

from ..lib.consultas import PREFIJO, Boveda, ConfiguracionInvalida
from ..lib.nucleo import (
    LIMITE_MAXIMO, MIMETYPES, RUTA_ADJUNTO, RUTA_EVENTO, ParametroInvalido, extension, leer_entero, leer_fecha_hora,
    llave_valida, nombre_archivo,
)

_logger = logging.getLogger(__name__)

# si una consulta tarda más que esto, Odoo está muy cargado: se corta y la API espera
TIEMPO_MAXIMO_CONSULTA = '30s'
ESPERA_SEGUNDOS = '60'


def _error(estado, codigo, mensaje, **cabeceras):
    return request.make_json_response(
        {'error': codigo, 'mensaje': mensaje}, status=estado,
        headers=[(k.replace('_', '-'), v) for k, v in cabeceras.items()])


def _archivo(adjunto, rol, valores, **contenido):
    respuesta = http.Stream(
        mimetype=MIMETYPES[extension(rol)], download_name=nombre_archivo(adjunto, rol, valores),
        etag=adjunto['sha1'], last_modified=adjunto['write_date'], **contenido,
    ).get_response(as_attachment=True)
    respuesta.headers['X-Odoo-Checksum-Sha1'] = adjunto['sha1'] or ''
    return respuesta


def _hashes_de_llaves():
    leer = request.env['ir.config_parameter'].sudo().get_param
    return [leer(PREFIJO + 'llave_hash'), leer(PREFIJO + 'llave_anterior_hash')]


def ruta_boveda(ruta):
    """Ruta GET de la bóveda: exige la llave de API y atiende la petición en una transacción de solo
    lectura, con un usuario técnico que no tiene ningún permiso."""
    def decorador(metodo):
        @http.route(ruta, type='http', auth='none', methods=['GET'], csrf=False, save_session=False, readonly=True)
        @functools.wraps(metodo)
        def envoltura(self, **parametros):
            if not llave_valida(request.httprequest.headers.get('Authorization'), _hashes_de_llaves()):
                _logger.warning("Bóveda Fiscal: llave rechazada desde %s en %s",
                                request.httprequest.remote_addr, request.httprequest.path)
                return _error(401, 'no_autorizado', "Llave de API ausente o incorrecta",
                              WWW_Authenticate='Bearer')
            request.update_env(user=request.env.ref('boveda_fiscal.usuario_tecnico').id)
            cr = request.env.cr
            # en las pruebas la transacción es la misma que crea los datos
            if not odoo.modules.module.current_test:
                cr.execute("SET TRANSACTION READ ONLY")
                cr.execute("SET LOCAL statement_timeout = %s", [TIEMPO_MAXIMO_CONSULTA])
            try:
                return metodo(self, Boveda(request.env), **parametros)
            except ParametroInvalido as e:
                return _error(400, 'parametro_invalido', str(e))
            except ConfiguracionInvalida as e:
                _logger.error("Bóveda Fiscal: configuración inválida: %s", e)
                return _error(503, 'configuracion_invalida', str(e))
            except psycopg2.errors.QueryCanceled:
                cr.rollback()
                return _error(503, 'ocupado', "La base de datos tardó demasiado", Retry_After=ESPERA_SEGUNDOS)
        return envoltura
    return decorador


class BovedaFiscal(http.Controller):

    @ruta_boveda('/boveda/v1/info')
    def info(self, boveda, **kw):
        return request.make_json_response({
            'contrato': 'v1',
            'modulo': get_manifest('boveda_fiscal')['version'],
            'odoo': release.version,
            'base': request.env.cr.dbname,
            **boveda.marcas(),
            'configuracion': boveda.parametros,
            'conteos': boveda.conteos(),
        })

    @ruta_boveda('/boveda/v1/documentos')
    def documentos(self, boveda, despues_de_id='0', limite=str(LIMITE_MAXIMO), modificado_desde=None,
                   adjunto_despues_de_id=None, **kw):
        if kw:
            # un filtro mal escrito e ignorado haría recorrer toda la base
            raise ParametroInvalido("parámetros desconocidos: %s" % ', '.join(sorted(kw)))
        return request.make_json_response(boveda.documentos(
            limite=leer_entero('limite', limite, 1, LIMITE_MAXIMO),
            despues_de_id=leer_entero('despues_de_id', despues_de_id, 0),
            modificado_desde=leer_fecha_hora(modificado_desde) if modificado_desde else None,
            adjunto_despues_de_id=(leer_entero('adjunto_despues_de_id', adjunto_despues_de_id, 0)
                                   if adjunto_despues_de_id else None),
        ))

    @ruta_boveda(RUTA_ADJUNTO % '<int:attachment_id>')
    def adjunto(self, boveda, attachment_id, **kw):
        encontrado = boveda.adjunto(attachment_id) if attachment_id <= 2147483647 else None
        if not encontrado:
            return _error(404, 'no_encontrado', "No es el JSON ni el PDF de un documento permitido")
        adjunto = encontrado[0]
        if not boveda.existe(adjunto):
            return _error(404, 'archivo_faltante', "El archivo no está en el filestore")
        ruta = boveda.ruta(adjunto)
        if ruta:
            return _archivo(*encontrado, type='path', path=ruta, size=os.path.getsize(ruta))
        return _archivo(*encontrado, type='data', data=boveda.leer(adjunto))

    @ruta_boveda(RUTA_EVENTO % '<int:move_id>')
    def invalidacion(self, boveda, move_id, **kw):
        encontrado = boveda.evento(move_id) if move_id <= 2147483647 else None
        if not encontrado:
            return _error(404, 'no_encontrado', "El documento no tiene un evento de invalidación aceptado")
        return _archivo(*encontrado, type='data', data=encontrado[0]['contenido'])
