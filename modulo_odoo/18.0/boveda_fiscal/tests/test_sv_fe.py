"""Pruebas con la localización real (sv_fe): ella arma el DTE, lo transmite, genera el JSON y el PDF y
lo invalida. Solo se simulan el firmador y Hacienda. Se omiten si sv_fe no está instalado."""
import json
import unittest
from datetime import timedelta
from unittest.mock import patch

from odoo import fields
from odoo.tests import tagged

from odoo.addons.account.tests.common import AccountTestInvoicingCommon

from ..lib.consultas import PREFIJO, Boveda

CLIENTE_MH = 'odoo.addons.sv_fe.models.mh_client.MHClient.'


@tagged('boveda_fiscal', 'post_install', '-at_install')
class TestSvFe(AccountTestInvoicingCommon):

    @classmethod
    def setUpClass(cls):
        super().setUpClass()
        if 'json_report' not in cls.env['account.move']._fields:
            raise unittest.SkipTest("sv_fe no está instalado")
        for grupo in ('sv_fe.admin_sv_fe', 'sales_team.group_sale_manager', 'base.group_system'):
            cls.env.user.groups_id += cls.env.ref(grupo)
        cls.desde = max(cls.env['account.move'].search([]).ids or [0])
        for ambiente in cls.env.ref('sv_fe.svfe_ambiente_0') + cls.env.ref('sv_fe.svfe_ambiente_1'):
            ambiente.write({
                'url': 'https://mh.invalid', 'firmador': 'https://firmador.invalid', 'user': 'u', 'password': 'p',
                'token': 'Bearer vigente', 'token_vencimiento': fields.Datetime.now() + timedelta(hours=5),
            })
        distrito = cls.env['sv_fe.distrito'].search([('municipio_id', '!=', False)], limit=1)
        datos = {
            'street': 'Calle 1', 'fe_municipio_id': distrito.municipio_id.id, 'fe_distrito_id': distrito.id,
            'fe_actividad_id': cls.env['sv_fe.actividad'].search([], limit=1).id, 'phone': '22222222',
        }
        cls.env.company.fe_ambiente_id = cls.env.ref('sv_fe.svfe_ambiente_1')
        cls.env.company.partner_id.write(dict(datos, nit='0614-010101-101-1', nrc='123456-7', email='e@x.sv'))
        cls.cliente = cls.env['res.partner'].create(dict(
            datos, name='Peña & Hijos "S.A." de C.V.', nit='0614-020202-102-2', email='c@x.sv'))
        secuencia = cls.env['ir.sequence'].create({'name': 'DTE', 'prefix': 'DTE-01-M001P001-', 'padding': 15})
        cls.company_data['default_journal_sale'].sv_sequence_id = cls.env['ir.sequence'].create(
            {'name': 'Ventas', 'prefix': 'FAC/', 'padding': 5})
        cls.tipo_documento = cls.env['odoosv.fiscal.document'].create({
            'name': 'Factura', 'sequencia_id': secuencia.id, 'fill_reversion': True,
            'fe_tipo_doc_id': cls.env['sv_fe.tipo_doc'].search([('codigo', '=', '01')], limit=1).id,
        })
        # sv_fe crea la plantilla sin reportes: cada empresa los agrega en su base
        cls.env['mail.template'].search([('codigo', '=', 'DTE-TMPL-01')]).report_template_ids = (
            cls.env.ref('sv_fe.dte_report_general_dte_ipcomla') + cls.env.ref('sv_fe.dte_report_json_dte'))
        # en las pruebas Odoo no llama a wkhtmltopdf: devuelve el HTML y lo dice, y el adjunto del
        # correo terminaría en .html.pdf
        reporte = cls.registry['ir.actions.report']
        original = reporte._render_qweb_pdf
        cls.startClassPatcher(patch.object(
            reporte, '_render_qweb_pdf', lambda *a, **kw: (original(*a, **kw)[0], 'pdf')))

    def emitir(self, estado='PROCESADO', archivos=True):
        """Factura publicada y transmitida; `estado` es lo que responde Hacienda."""
        move = self.env['account.move'].create({
            'move_type': 'out_invoice', 'partner_id': self.cliente.id, 'invoice_date': fields.Date.today(),
            'tipo_documento_id': self.tipo_documento.id, 'tipo_ingresodte': '3', 'tipo_operaciondte': '1',
            'invoice_line_ids': [fields.Command.create({
                'product_id': self.product_a.id, 'quantity': 1, 'price_unit': 100, 'tax_ids': []})],
        })
        move.action_post()
        # como en la cola de trabajos: fuera de ella, sv_fe hace commit al asignar el número de control
        move = move.with_context(job_uuid='prueba')
        respuesta = {'estado': estado, 'selloRecibido': '2026SELLO' if estado == 'PROCESADO' else None}
        with patch(CLIENTE_MH + 'firmar', return_value='eyJhbGciOiJSUzUxMiJ9.firma'), \
                patch(CLIENTE_MH + 'recepcion_dte', return_value=(json.dumps(respuesta), respuesta)):
            self.assertEqual(move._fe_transmitir(), estado)
        if archivos:
            move.generar_reporte_pdf_simple()
        return move

    def invalidar(self, move, estado='PROCESADO', correo=True):
        """Con `correo`, como en el punto de venta: invalida y envía el correo en la misma transacción."""
        respuesta = {'estado': estado, 'selloRecibido': '2026INVALIDACION' if estado == 'PROCESADO' else None}
        with patch(CLIENTE_MH + 'firmar', return_value='eyJ.evento'), \
                patch(CLIENTE_MH + 'invalidar_dte', return_value=(json.dumps(respuesta), respuesta)):
            if correo:
                move.revertir_fe()
            else:
                move._fe_invalidar()
        self.assertEqual(move.dte_estado, 'INVALIDADO' if estado == 'PROCESADO' else 'PROCESADO')

    def documentos(self, **filtros):
        self.env.flush_all()
        return {d['move_id']: d for d in Boveda(self.env).documentos(200, self.desde, **filtros)['documentos']}

    # ------------------------------------------------------------------
    def test_factura_procesada(self):
        move = self.emitir()
        doc = self.documentos()[move.id]
        self.assertEqual(doc['anomalias'], [])
        self.assertEqual((doc['codigo_generacion'], doc['numero_control'], doc['tipo_dte'], doc['monto_total']),
                         (move.uuid, move.control, '01', '100.00'))
        self.assertEqual(doc['receptor'], {'documento': '06140202021022', 'nombre': self.cliente.name})
        json_, pdf = doc['adjuntos']
        # el JSON solo está en el campo; el PDF también en el chatter, si el reporte se guarda como adjunto
        en_chatter = bool(self.env.ref('sv_fe.dte_report_general_dte_ipcomla').attachment)
        self.assertEqual((json_['campo'], json_['nombre'], json_['descartados']), ('json_report', move.control + '.json', 0))
        self.assertEqual((pdf['campo'], pdf['nombre'], pdf['descartados']), (
            (None, move.control + '.pdf', 1) if en_chatter else ('pdf_report', move.control + '.pdf', 0)))
        boveda = Boveda(self.env)
        contenido = boveda.leer(boveda.adjunto(json_['attachment_id'])[0])
        self.assertEqual(json.loads(contenido)['selloRecepcion'], '2026SELLO')

    def test_fecha_de_transmision_y_conteo_por_mes(self):
        # confirmada en un mes y transmitida (o reintentada) en otro: Hacienda la tiene en el segundo
        move = self.emitir()
        move.date_confirm = '2020-01-15 12:00:00'
        fec_emi = json.loads(move.doc_json)['identificacion']['fecEmi']
        self.assertEqual(self.documentos()[move.id]['fecha_emision'], fec_emi)
        por_mes = Boveda(self.env).conteos()['por_mes']
        self.assertNotIn('2020-01', por_mes)
        self.assertTrue(por_mes[fec_emi[:7]]['PROCESADO'])

    def test_invalidada(self):
        move = self.emitir()
        move.enviar_correo_dte()
        antes = self.documentos()[move.id]
        self.env.cr.execute("UPDATE account_move SET write_date = '2020-01-01' WHERE id = %s", [move.id])
        # el correo de emisión salió antes; aquí todo ocurre en el mismo segundo
        self.env.cr.execute("UPDATE mail_message SET date = date - interval '1 minute' "
                            "WHERE model = 'account.move' AND res_id = %s", [move.id])
        self.env.invalidate_all()
        self.invalidar(move)
        doc = self.documentos(modificado_desde=fields.Datetime.now() - timedelta(hours=1))[move.id]
        self.assertEqual((doc['estado_dte'], doc['anomalias']), ('INVALIDADO', []))
        self.assertEqual(doc['adjuntos'][:2], antes['adjuntos'], "los originales no cambian")
        evento, pdf = doc['adjuntos'][2:]
        self.assertEqual((evento['rol'], evento['nombre']), ('invalidacion_json', move.control + '.invalidacion.json'))
        self.assertEqual((pdf['rol'], pdf['nombre'], pdf['descartados']), ('invalidacion_pdf', move.control + '.pdf', 0))

        boveda = Boveda(self.env)
        datos = json.loads(boveda.evento(move.id)[0]['contenido'])
        self.assertEqual((datos.pop('firmaElectronica'), datos.pop('selloRecibido')), ('eyJ.evento', '2026INVALIDACION'))
        self.assertEqual(datos, json.loads(move.reversion_json))
        self.assertEqual(datos['documento']['codigoGeneracion'], move.uuid)
        marca = b'INVALIDADO'
        self.assertIn(marca, boveda.leer(boveda.adjunto(pdf['attachment_id'])[0]))
        self.assertNotIn(marca, boveda.leer(boveda.adjunto(antes['adjuntos'][1]['attachment_id'])[0]))

    def test_invalidada_con_el_correo_pendiente(self):
        move = self.emitir()
        self.invalidar(move, correo=False)
        doc = self.documentos()[move.id]
        self.assertEqual([a['rol'] for a in doc['adjuntos']], ['dte_json', 'dte_pdf', 'invalidacion_json'])
        self.assertEqual([(a['tipo'], a['rol']) for a in doc['anomalias']], [('falta_adjunto', 'invalidacion_pdf')])
        marca = max(self.env['ir.attachment'].search([]).ids)
        move.enviar_correo_dte()
        self.assertEqual(self.documentos(adjunto_despues_de_id=marca)[move.id]['anomalias'], [])

    def test_invalidacion_rechazada(self):
        move = self.emitir()
        self.invalidar(move, 'RECHAZADO')
        self.assertTrue(move.reversion_json)
        doc = self.documentos()[move.id]
        self.assertEqual(([a['rol'] for a in doc['adjuntos']], doc['anomalias']), (['dte_json', 'dte_pdf'], []))

    def test_casos_sin_archivo_oficial(self):
        sin_archivos = self.emitir(archivos=False)
        rechazada = self.emitir('RECHAZADO')
        docs = self.documentos()
        self.assertEqual([(a['tipo'], a['rol']) for a in docs[sin_archivos.id]['anomalias']],
                         [('falta_adjunto', 'dte_json'), ('falta_adjunto', 'dte_pdf')])
        self.assertNotIn(rechazada.id, docs)

        # sv_fe genera los archivos una sola vez: si fue antes del sello, el JSON se queda sin él
        respuesta = {'estado': 'PROCESADO', 'selloRecibido': '2026SELLO'}
        with patch(CLIENTE_MH + 'firmar', return_value='eyJ.firma'), \
                patch(CLIENTE_MH + 'recepcion_dte', return_value=(json.dumps(respuesta), respuesta)):
            rechazada._fe_transmitir()
        rechazada.generar_reporte_pdf_simple()
        self.assertEqual([a['tipo'] for a in self.documentos()[rechazada.id]['anomalias']], ['json_sin_sello'])

    def test_ambiente_de_pruebas(self):
        self.env.company.fe_ambiente_id = self.env.ref('sv_fe.svfe_ambiente_0')
        move = self.emitir()
        doc = self.documentos()[move.id]
        self.assertEqual(([a['tipo'] for a in doc['anomalias']], doc['adjuntos']), (['ambiente_de_pruebas'], []))
        self.env['ir.config_parameter'].set_param(PREFIJO + 'aceptar_pruebas', 'True')
        self.assertEqual(len(self.documentos()[move.id]['adjuntos']), 2)
