"""Pruebas de las rutas contra un account.move estándar: la configuración apunta a campos que ya
trae Odoo, así que no hace falta ninguna localización."""
import base64
import hashlib
import json
import os
from datetime import datetime

from odoo.exceptions import AccessError, ValidationError
from odoo.tests import HttpCase, new_test_user, tagged
from odoo.tools import mute_logger

from ..lib.consultas import PREFIJO, Boveda
from ..lib.nucleo import hash_llave

LLAVE = 'llave-de-prueba'
PARAMETROS = {
    'campo_estado': 'invoice_origin', 'valores_procesado': 'PROCESADO', 'valores_invalidado': 'INVALIDADO, ANULADO',
    'campo_codigo': 'invoice_source_email', 'campo_control': 'ref', 'campo_tipo': None,
    'campo_fecha': 'invoice_date', 'campo_json': 'incoterm_location', 'aceptar_pruebas': None,
    'dte_json_campos': None, 'dte_json_nombres': '{numero_control}.json',
    'dte_pdf_campos': 'invoice_pdf_report_file', 'dte_pdf_nombres': '{numero_control}.pdf',
    'campo_evento': 'payment_reference', 'campo_evento_firma': None, 'campo_evento_sello': 'access_token',
    'invalidacion_json_campos': None, 'invalidacion_json_nombres': None,
    'invalidacion_pdf_campos': None, 'invalidacion_pdf_nombres': None,
    'invalidacion_pdf_correo': '{numero_control}.pdf',
    'llave_hash': hash_llave(LLAVE), 'llave_anterior_hash': None,
}
CONTROLADOR = 'odoo.addons.boveda_fiscal.controllers.main'


@tagged('boveda_fiscal', 'post_install', '-at_install')
class TestRutas(HttpCase):

    def setUp(self):
        super().setUp()
        self.parametros = self.env['ir.config_parameter']
        for clave, valor in PARAMETROS.items():
            self.parametros.set_param(PREFIJO + clave, valor)
        self.diario = self.env['account.journal'].create({'name': 'Bóveda', 'code': 'BOVX', 'type': 'general'})
        # para no depender de lo que ya haya en la base
        self.desde = max(self.env['account.move'].with_context(active_test=False).search([]).ids or [0])

    def asiento(self, n, estado='PROCESADO', archivos=True, **kw):
        control, codigo = 'DTE-01-M001P001-%015d' % n, 'CODIGO-%s' % n
        move = self.env['account.move'].create(dict({
            'move_type': 'entry', 'journal_id': self.diario.id, 'ref': control, 'invoice_origin': estado,
            'invoice_source_email': codigo, 'invoice_date': '2026-10-31',
        }, **kw))
        if archivos:
            self.adjuntar(move, control + '.json', json.dumps({
                'identificacion': {'codigoGeneracion': codigo, 'fecEmi': '2026-11-01', 'ambiente': '01'}}).encode())
            self.adjuntar(move, control + '.pdf', b'%PDF-' + codigo.encode())
        return move

    def adjuntar(self, registro, nombre, contenido, **kw):
        adjunto = self.env['ir.attachment'].create(dict({
            'name': nombre, 'raw': contenido, 'res_model': registro._name, 'res_id': registro.id}, **kw))
        self.env.flush_all()
        return adjunto

    def correo(self, move, fecha, contenido):
        """Correo sobre el asiento, como los deja mail.template: el adjunto cuelga del mensaje."""
        mensaje = self.env['mail.message'].create({
            'model': 'account.move', 'res_id': move.id, 'message_type': 'email_outgoing', 'date': fecha})
        return self.adjuntar(mensaje, move.ref + '.pdf', contenido)

    def evento(self, n):
        return {'payment_reference': json.dumps({
            'identificacion': {'codigoGeneracion': 'EVENTO', 'fecAnula': '2026-11-30', 'horAnula': '15:14:03'},
            'documento': {'codigoGeneracion': 'CODIGO-%s' % n}}), 'access_token': 'SELLO'}

    def pedir(self, ruta, llave=LLAVE, **parametros):
        self.env.flush_all()
        consulta = '?' + '&'.join('%s=%s' % p for p in parametros.items()) if parametros else ''
        return self.url_open('/boveda/v1/' + ruta + consulta,
                             headers={'Authorization': 'Bearer ' + llave} if llave else {})

    def documentos(self, **parametros):
        respuesta = self.pedir('documentos', **dict({'despues_de_id': self.desde}, **parametros))
        self.assertEqual(respuesta.status_code, 200, respuesta.text)
        return respuesta.json()

    def ids(self, **parametros):
        return [d['move_id'] for d in self.documentos(**parametros)['documentos']]

    # ------------------------------------------------------------------ autenticación
    @mute_logger(CONTROLADOR)
    def test_llave(self):
        move = self.asiento(1)
        rutas = ['info', 'documentos', 'adjuntos/%s' % self.env['ir.attachment'].search(
            [('res_model', '=', 'account.move'), ('res_id', '=', move.id)], limit=1).id]
        for ruta in rutas:
            self.assertEqual(self.pedir(ruta).status_code, 200, ruta)
            for llave in (None, 'otra', PARAMETROS['llave_hash']):
                respuesta = self.pedir(ruta, llave=llave)
                self.assertEqual((respuesta.status_code, respuesta.json()['error']), (401, 'no_autorizado'), ruta)
                self.assertEqual(respuesta.headers['WWW-Authenticate'], 'Bearer')

    @mute_logger(CONTROLADOR)
    def test_sin_llave_configurada_no_entra_nadie(self):
        self.parametros.set_param(PREFIJO + 'llave_hash', False)
        for llave in ('', 'x', 'False', LLAVE):
            self.assertEqual(self.pedir('info', llave=llave).status_code, 401)

    @mute_logger(CONTROLADOR)
    def test_rotacion_de_llave(self):
        ajustes = self.env['res.config.settings'].create({})
        accion = ajustes.action_boveda_generar_llave()
        nueva = accion['context']['default_llave']
        self.assertEqual([self.pedir('info', llave=k).status_code for k in (LLAVE, nueva)], [200, 200])
        ajustes.action_boveda_retirar_llave_anterior()
        self.assertEqual([self.pedir('info', llave=k).status_code for k in (LLAVE, nueva)], [401, 200])
        guardado = self.parametros.search([('key', '=like', PREFIJO + '%')]).mapped('value')
        self.assertNotIn(nueva, guardado, "la llave no se guarda, solo su hash")

    def test_llave_solo_para_administradores(self):
        usuario = new_test_user(self.env, 'contador_boveda', groups='base.group_user,account.group_account_manager')
        ajustes = self.env['res.config.settings'].with_user(usuario)
        with self.assertRaises(AccessError):
            ajustes.action_boveda_generar_llave()
        with self.assertRaises(AccessError):
            ajustes.action_boveda_retirar_llave_anterior()

    def test_usuario_tecnico_sin_permisos(self):
        usuario = self.env.ref('boveda_fiscal.usuario_tecnico')
        self.assertFalse(usuario.active or usuario.group_ids)
        self.assertTrue(usuario.share, "un usuario interno consumiría una licencia")
        for modelo in ('account.move', 'res.partner', 'ir.config_parameter', 'res.users'):
            for operacion in ('write', 'create', 'unlink'):
                self.assertFalse(self.env[modelo].with_user(usuario).has_access(operacion), (modelo, operacion))

    # ------------------------------------------------------------------ /documentos
    def test_solo_estados_permitidos(self):
        procesado, invalidado, anulado = self.asiento(1), self.asiento(2, 'INVALIDADO'), self.asiento(3, 'ANULADO')
        for n, estado in enumerate(('RECHAZADO', 'EN COLA', 'procesado', False), 4):
            self.asiento(n, estado)
        docs = self.documentos()['documentos']
        self.assertEqual([(d['move_id'], d['estado_dte']) for d in docs], [
            (procesado.id, 'PROCESADO'), (invalidado.id, 'INVALIDADO'), (anulado.id, 'INVALIDADO')])

    def test_contrato(self):
        move = self.asiento(1)
        adjuntos = self.env['ir.attachment'].search(
            [('res_model', '=', 'account.move'), ('res_id', '=', move.id)], order='id')
        doc = self.documentos()['documentos'][0]
        self.assertEqual(list(doc), [
            'move_id', 'move_name', 'codigo_generacion', 'numero_control', 'tipo_dte', 'estado_dte', 'fecha_emision',
            'receptor', 'monto_total', 'moneda', 'write_date', 'adjuntos', 'anomalias'])
        self.assertEqual((doc['codigo_generacion'], doc['numero_control'], doc['fecha_emision']),
                         ('CODIGO-1', move.ref, '2026-11-01'))
        self.assertEqual((doc['monto_total'], doc['moneda']), ('0.00', move.currency_id.name))
        self.assertEqual(doc['anomalias'], [])
        self.assertEqual([(a['rol'], a['attachment_id'], a['sha1'], a['tamano'], a['ruta']) for a in doc['adjuntos']], [
            (rol, a.id, a.checksum, a.file_size, '/boveda/v1/adjuntos/%s' % a.id)
            for rol, a in zip(('dte_json', 'dte_pdf'), adjuntos)])

    def test_paginacion(self):
        ids = [self.asiento(n).id for n in range(1, 6)]
        vistos, cursor, paginas = [], self.desde, 0
        while cursor is not None:
            pagina = self.documentos(despues_de_id=cursor, limite=2)
            vistos += [d['move_id'] for d in pagina['documentos']]
            cursor = pagina['siguiente_despues_de_id']
            paginas += 1
        self.assertEqual((vistos, paginas), (ids, 3))
        # una página llena que es la última no debe prometer otra
        self.assertIsNone(self.documentos(limite=5)['siguiente_despues_de_id'])

    def test_reenvio_toma_el_ultimo(self):
        move = self.asiento(1)
        nuevo = self.adjuntar(move, move.ref + '.pdf', b'%PDF-corregido')
        self.adjuntar(move, 'orden de compra.pdf', b'%PDF-ajeno')
        self.adjuntar(move, 'INV_2026_1.pdf', b'%PDF-odoo', res_field='extract_attachment')
        pdf = self.documentos()['documentos'][0]['adjuntos'][1]
        self.assertEqual((pdf['attachment_id'], pdf['descartados']), (nuevo.id, 1))

    def test_campo_binario_reescrito(self):
        move = self.asiento(1)
        move.invoice_pdf_report_file = base64.b64encode(b'%PDF-v1')
        self.env.flush_all()
        self.env.cr.execute("UPDATE ir_attachment SET create_date = create_date - interval '1 day' "
                            "WHERE res_field = 'invoice_pdf_report_file' AND res_id = %s RETURNING id", [move.id])
        adjunto_id = self.env.cr.fetchone()[0]
        self.env.cr.execute("UPDATE ir_attachment SET write_date = write_date + interval '1 day' WHERE id = %s", [adjunto_id])
        pdf = self.documentos()['documentos'][0]['adjuntos'][1]
        self.assertEqual((pdf['attachment_id'], pdf['campo'], pdf['nombre']),
                         (adjunto_id, 'invoice_pdf_report_file', move.ref + '.pdf'))

    def test_incremental(self):
        viejo, modificado, reenviado = (self.asiento(n) for n in (1, 2, 3))
        marca = max(self.env['ir.attachment'].search([('res_id', '=', reenviado.id)]).ids)
        self.env.flush_all()
        self.env.cr.execute("UPDATE account_move SET write_date = '2020-01-01' WHERE id = ANY(%s)",
                            [[viejo.id, reenviado.id]])
        self.env.cr.execute("UPDATE account_move SET write_date = '2026-11-30 21:14:03' WHERE id = %s", [modificado.id])
        self.env['ir.attachment'].create({
            'name': reenviado.ref + '.pdf', 'raw': b'%PDF-2', 'res_model': 'account.move', 'res_id': reenviado.id})
        fecha = '2026-11-30T21:14:03Z'
        self.assertEqual(self.ids(modificado_desde=fecha), [modificado.id])
        self.assertEqual(self.ids(modificado_desde='2026-11-30T21:14:04Z'), [])
        self.assertEqual(self.ids(adjunto_despues_de_id=marca), [reenviado.id])
        self.assertEqual(self.ids(modificado_desde=fecha, adjunto_despues_de_id=marca), [modificado.id, reenviado.id])
        self.assertEqual(self.ids(modificado_desde=fecha, adjunto_despues_de_id=marca, despues_de_id=modificado.id),
                         [reenviado.id])

    def test_parametros_invalidos(self):
        for parametros in ({'limite': 201}, {'limite': 0}, {'despues_de_id': 'x'}, {'modificado_desde': 'ayer'},
                           {'adjunto_despues_de_id': -1}, {'modificado_dsde': '2026-01-01'}):
            respuesta = self.pedir('documentos', **parametros)
            self.assertEqual((respuesta.status_code, respuesta.json()['error']), (400, 'parametro_invalido'), parametros)

    def test_archivo_faltante(self):
        move = self.asiento(1)
        pdf = self.env['ir.attachment'].search([('res_id', '=', move.id), ('name', '=', move.ref + '.pdf')])
        os.unlink(pdf._full_path(pdf.store_fname))
        doc = self.documentos()['documentos'][0]
        self.assertEqual([(a['tipo'], a['attachment_id']) for a in doc['anomalias']], [('archivo_faltante', pdf.id)])
        self.assertEqual([a['rol'] for a in doc['adjuntos']], ['dte_json'])
        respuesta = self.pedir('adjuntos/%s' % pdf.id)
        self.assertEqual((respuesta.status_code, respuesta.json()['error']), (404, 'archivo_faltante'))

    # ------------------------------------------------------------------ invalidación
    def test_invalidacion(self):
        move = self.asiento(1, 'INVALIDADO', **self.evento(1))
        emision = self.correo(move, '2026-11-30 21:14:02', b'%PDF-emision')
        self.correo(move, '2026-11-30 21:14:03', b'%PDF-invalidado')
        reenvio = self.correo(move, '2026-12-05 10:00:00', b'%PDF-invalidado, reenvio')
        doc = self.documentos()['documentos'][0]
        self.assertEqual(doc['anomalias'], [])
        self.assertEqual([a['rol'] for a in doc['adjuntos']], ['dte_json', 'dte_pdf', 'invalidacion_json', 'invalidacion_pdf'])
        evento, pdf = doc['adjuntos'][2:]
        self.assertEqual((pdf['attachment_id'], pdf['descartados']), (reenvio.id, 1), "el de emisión ni siquiera cuenta")
        self.assertEqual((evento['attachment_id'], evento['campo'], evento['creado']),
                         (None, 'payment_reference', '2026-11-30T21:14:03Z'))
        for archivo in (evento, pdf):
            respuesta = self.pedir(archivo['ruta'][len('/boveda/v1/'):])
            self.assertEqual(respuesta.status_code, 200)
            self.assertEqual(hashlib.sha1(respuesta.content).hexdigest(), archivo['sha1'])
            self.assertEqual(respuesta.headers['X-Odoo-Checksum-Sha1'], archivo['sha1'])
            self.assertEqual(int(respuesta.headers['Content-Length']), archivo['tamano'])
            self.assertIn(archivo['nombre'], respuesta.headers['Content-Disposition'])
        datos = self.pedir('documentos/%s/invalidacion' % move.id).json()
        self.assertEqual(datos, dict(json.loads(move.payment_reference), selloRecibido='SELLO'),
                         "sin campo de firma configurado, no se agrega")
        self.assertEqual(self.pedir('adjuntos/%s' % emision.id).status_code, 404)

    def test_invalidacion_incompleta(self):
        self.asiento(1, 'INVALIDADO')
        self.asiento(2, 'INVALIDADO', **dict(self.evento(2), access_token=False))
        anomalias = [[(a['tipo'], a['rol']) for a in d['anomalias']] for d in self.documentos()['documentos']]
        self.assertEqual(anomalias, [
            [('falta_adjunto', 'invalidacion_json'), ('falta_adjunto', 'invalidacion_pdf')],
            [('json_sin_sello', 'invalidacion_json'), ('falta_adjunto', 'invalidacion_pdf')]])

    def test_evento_de_un_documento_no_invalidado(self):
        # la invalidación está en cola o Hacienda la rechazó: el evento está escrito, pero no vale
        move, rechazado = self.asiento(1, **self.evento(1)), self.asiento(2, 'RECHAZADO', **self.evento(2))
        correo = self.correo(move, '2026-12-05 10:00:00', b'%PDF-reenvio')
        doc = self.documentos()['documentos'][0]
        self.assertEqual((doc['move_id'], [a['rol'] for a in doc['adjuntos']], doc['anomalias']),
                         (move.id, ['dte_json', 'dte_pdf'], []))
        for ruta in ['documentos/%s/invalidacion' % i for i in (move.id, rechazado.id, 0, 99999999999)] + [
                'adjuntos/%s' % correo.id]:
            respuesta = self.pedir(ruta)
            self.assertEqual((respuesta.status_code, respuesta.json()['error']), (404, 'no_encontrado'), ruta)
        with mute_logger(CONTROLADOR):
            self.assertEqual(self.pedir('documentos/%s/invalidacion' % move.id, llave=None).status_code, 401)

    def test_incremental_con_el_correo_de_invalidacion(self):
        # el correo se reintenta en la noche, cuando el asiento ya no cambia
        invalidado, procesado = self.asiento(1, 'INVALIDADO', **self.evento(1)), self.asiento(2)
        marca = max(self.env['ir.attachment'].search([]).ids)
        self.assertEqual(self.ids(adjunto_despues_de_id=marca), [])
        for move in (invalidado, procesado):
            self.correo(move, '2026-12-05 10:00:00', b'%PDF-x')
        self.assertEqual(self.ids(adjunto_despues_de_id=marca), [invalidado.id], "los demás reenvíos no aportan nada")

    # ------------------------------------------------------------------ /adjuntos
    def test_descarga(self):
        self.asiento(1)
        for adjunto, tipo in zip(self.documentos()['documentos'][0]['adjuntos'], ('application/json', 'application/pdf')):
            respuesta = self.pedir('adjuntos/%s' % adjunto['attachment_id'])
            self.assertEqual(respuesta.status_code, 200)
            self.assertEqual(hashlib.sha1(respuesta.content).hexdigest(), adjunto['sha1'])
            self.assertEqual(respuesta.headers['X-Odoo-Checksum-Sha1'], adjunto['sha1'])
            self.assertEqual(int(respuesta.headers['Content-Length']), adjunto['tamano'])
            self.assertEqual(respuesta.headers['Content-Type'].split(';')[0], tipo)
            self.assertIn(adjunto['nombre'], respuesta.headers['Content-Disposition'])

    def test_contenido_en_la_base(self):
        self.parametros.set_param('ir_attachment.location', 'db')
        self.asiento(1)
        doc = self.documentos()['documentos'][0]
        self.assertEqual((len(doc['adjuntos']), doc['anomalias']), (2, []))
        respuesta = self.pedir('adjuntos/%s' % doc['adjuntos'][1]['attachment_id'])
        self.assertEqual(respuesta.content, b'%PDF-CODIGO-1')

    def test_adjuntos_ajenos(self):
        move, rechazado = self.asiento(1), self.asiento(2, 'RECHAZADO')
        nombre = move.ref + '.pdf'
        ajenos = [
            self.env['ir.attachment'].search([('res_id', '=', rechazado.id), ('name', 'like', '.pdf')]),
            self.adjuntar(self.env.company.partner_id, nombre, b'%PDF-otro modelo'),
            self.adjuntar(move, 'contrato.pdf', b'%PDF-no es el DTE'),
            self.adjuntar(move, nombre, b'%PDF-otro campo', res_field='extract_attachment'),
            self.env['ir.attachment'].create({'name': nombre, 'raw': b'%PDF-suelto', 'res_model': 'account.move'}),
            self.env['ir.attachment'].create({'name': nombre, 'type': 'url', 'url': '/x', 'res_model': 'account.move',
                                              'res_id': move.id}),
        ]
        for attachment_id in [a.id for a in ajenos] + [0, 2147483647, 99999999999]:
            respuesta = self.pedir('adjuntos/%s' % attachment_id)
            self.assertEqual((respuesta.status_code, respuesta.json()['error']), (404, 'no_encontrado'), attachment_id)

    # ------------------------------------------------------------------ /info y configuración
    def test_info(self):
        antes = self.pedir('info').json()['conteos']
        self.asiento(1, incoterm_location='{"identificacion": {"fecEmi": "2031-02-01"}, "x": {"fecEmi": "1999-01-01"}}')
        self.asiento(2, 'ANULADO', incoterm_location='{"fecEmi":"2031-02-28"}')
        self.asiento(3, invoice_date='2031-03-31')
        self.asiento(4, 'RECHAZADO')
        info = self.pedir('info').json()
        self.assertEqual((info['contrato'], info['base']), ('v1', self.env.cr.dbname))
        self.assertTrue(info['modulo'].startswith('19.0.'))
        self.assertNotIn(PARAMETROS['llave_hash'], json.dumps(info))
        self.assertTrue(datetime.strptime(info['hora'], '%Y-%m-%dT%H:%M:%SZ'))
        conteos = info['conteos']
        self.assertEqual(conteos['por_mes']['2031-02'], {'PROCESADO': 1, 'INVALIDADO': 1})
        self.assertEqual(conteos['por_mes']['2031-03'], {'PROCESADO': 1, 'INVALIDADO': 0})
        self.assertEqual(conteos['por_estado']['PROCESADO'], antes['por_estado']['PROCESADO'] + 2)
        self.assertEqual(conteos['otros_estados']['RECHAZADO'], antes['otros_estados'].get('RECHAZADO', 0) + 1)
        self.assertIn(self.env.company.id, [c['id'] for c in conteos['companias']])

    @mute_logger(CONTROLADOR)
    def test_configuracion_invalida(self):
        for parametro, valor in (
            ('campo_estado', None), ('campo_estado', 'no_existe'), ('campo_estado', 'id; DROP TABLE account_move'),
            ('campo_estado', 'payment_count'), ('campo_fecha', 'ref'), ('dte_pdf_campos', 'ref'),
            ('valores_procesado', ' , '),
        ):
            with self.subTest(parametro=parametro, valor=valor):
                anterior = self.parametros.get_param(PREFIJO + parametro)
                self.parametros.set_param(PREFIJO + parametro, valor)
                respuesta = self.pedir('info')
                self.assertEqual((respuesta.status_code, respuesta.json()['error']), (503, 'configuracion_invalida'))
                self.assertIn(parametro, respuesta.json()['mensaje'])
                self.parametros.set_param(PREFIJO + parametro, anterior)

    def test_ajustes(self):
        Ajustes = self.env['res.config.settings']
        with self.assertRaises(ValidationError):
            Ajustes.create({'boveda_campo_codigo': 'no_existe'}).execute()
        # assertRaises deshace el savepoint, pero no la caché de parámetros (en una petición real sí se limpia)
        self.env.registry.clear_cache('stable')
        # vaciar un campo lo desactiva, no vuelve al valor inicial
        Ajustes.create({'boveda_dte_pdf_campos': False, 'boveda_dte_pdf_nombres': '*.pdf'}).execute()
        self.assertEqual(Boveda(self.env).reglas['dte_pdf'].campos, ())
        self.assertFalse(Ajustes.create({}).boveda_dte_pdf_campos)
        # con una configuración que ya era inválida, guardar otros ajustes no debe fallar
        self.parametros.set_param(PREFIJO + 'campo_codigo', 'no_existe')
        Ajustes.create({}).execute()
