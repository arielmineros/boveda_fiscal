"""Pruebas de la lógica pura, sin base de datos."""
import hashlib
import json
from datetime import datetime
from decimal import Decimal

from odoo.tests import BaseCase, tagged

from ..lib import nucleo

CODIGO = '3F2A9C1E-5B7D-4E8A-9C21-7D4E5F6A8B90'
CONTROL = 'DTE-01-M001P001-000000000001234'
DIA = datetime(2026, 11, 30, 21, 14, 3)


def dte(**cambios):
    datos = {
        'identificacion': {'ambiente': '01', 'tipoDte': '01', 'codigoGeneracion': CODIGO, 'fecEmi': '2026-11-30'},
        'receptor': {'numDocumento': '06141234567890', 'nombre': 'Cliente S.A. de C.V.'},
        'selloRecepcion': '2026ABC',
    }
    datos.update(cambios)
    return json.dumps(datos).encode()


class Almacen:
    """Filestore en memoria: {id de adjunto: bytes}."""

    def __init__(self):
        self.archivos = {}

    def leer(self, adjunto):
        return self.archivos.get(adjunto['id'])

    def existe(self, adjunto):
        return adjunto['id'] in self.archivos


@tagged('boveda_fiscal')
class TestNucleo(BaseCase):

    def setUp(self):
        super().setUp()
        self.almacen = Almacen()
        self.reglas = {
            nucleo.DTE_JSON: nucleo.Regla('json_report', '{numero_control}.json'),
            nucleo.DTE_PDF: nucleo.Regla('pdf_report', '{numero_control}.pdf'),
            nucleo.INVALIDACION_JSON: nucleo.Regla('', '{numero_control}.invalidacion.json'),
            nucleo.INVALIDACION_PDF: nucleo.Regla(),
        }
        self.fila = {
            'move_id': 7, 'move_name': 'FAC/2026/01234', 'codigo_generacion': CODIGO, 'numero_control': CONTROL,
            'tipo_dte': '01', 'estado_dte': nucleo.PROCESADO, 'fecha_emision': '2026-11-29',
            'monto_total': Decimal('1130'), 'moneda': 'USD', 'write_date': DIA,
            'receptor_documento': None, 'receptor_nombre': 'Contacto de Odoo', 'evento': None,
        }

    def adjunto(self, id_, nombre, contenido=b'x', campo=None, creado=DIA, escrito=DIA, **kw):
        if contenido is not None:
            self.almacen.archivos[id_] = contenido
        return dict({
            'id': id_, 'nombre': nombre, 'res_field': campo, 'create_date': creado, 'write_date': escrito,
            'sha1': hashlib.sha1(contenido or b'').hexdigest(), 'tamano': len(contenido or b''),
        }, **kw)

    def armar(self, *adjuntos, **kw):
        return nucleo.armar_documento(self.fila, list(adjuntos), self.reglas, self.almacen, **kw)

    def anomalias(self, documento):
        return [(a['tipo'], a['rol']) for a in documento['anomalias']]

    # ------------------------------------------------------------------ documento
    def test_documento_completo(self):
        doc = self.armar(
            self.adjunto(1, 'pdf_report', campo='pdf_report'),
            self.adjunto(2, CONTROL + '.pdf'),
            self.adjunto(3, 'json_report', dte(), campo='json_report'))
        self.assertEqual(doc['anomalias'], [])
        self.assertEqual([(a['rol'], a['attachment_id'], a['nombre'], a['descartados']) for a in doc['adjuntos']], [
            ('dte_json', 3, CONTROL + '.json', 0), ('dte_pdf', 2, CONTROL + '.pdf', 1)])
        self.assertEqual(doc['receptor'], {'documento': '06141234567890', 'nombre': 'Cliente S.A. de C.V.'})
        self.assertEqual(doc['fecha_emision'], '2026-11-30', "manda fecEmi del DTE, no la fecha del asiento")
        self.assertEqual(doc['monto_total'], '1130.00')
        self.assertEqual(doc['write_date'], '2026-11-30T21:14:03Z')

    def test_sin_json_usa_los_datos_de_odoo(self):
        doc = self.armar(self.adjunto(2, CONTROL + '.pdf'))
        self.assertEqual(self.anomalias(doc), [('falta_adjunto', 'dte_json')])
        self.assertEqual([a['rol'] for a in doc['adjuntos']], ['dte_pdf'])
        self.assertEqual((doc['fecha_emision'], doc['receptor']['nombre']), ('2026-11-29', 'Contacto de Odoo'))

    def test_consumidor_final_sin_receptor(self):
        doc = self.armar(self.adjunto(3, CONTROL + '.json', dte(receptor=None)), self.adjunto(2, CONTROL + '.pdf'))
        self.assertEqual(doc['anomalias'], [])
        self.assertEqual(doc['receptor']['nombre'], 'Contacto de Odoo')

    def test_json_con_anomalia_no_se_entrega(self):
        otro = {'codigoGeneracion': 'OTRO', 'ambiente': '01'}
        for contenido, esperado in (
            (dte(identificacion=otro), 'codigo_generacion_distinto'),
            (dte(identificacion=None), 'codigo_generacion_distinto'),
            (dte(selloRecepcion=None), 'json_sin_sello'),
            (b'<html/>', 'json_ilegible'),
            (b'[1]', 'json_ilegible'),
            (None, 'archivo_faltante'),
        ):
            with self.subTest(esperado=esperado, contenido=contenido):
                self.almacen.archivos.clear()
                doc = self.armar(self.adjunto(3, CONTROL + '.json', contenido), self.adjunto(2, CONTROL + '.pdf'))
                self.assertEqual(self.anomalias(doc), [(esperado, 'dte_json')])
                self.assertEqual(doc['anomalias'][0]['attachment_id'], 3)
                self.assertEqual([a['rol'] for a in doc['adjuntos']], ['dte_pdf'])

    def test_sha1_distinto(self):
        doc = self.armar(self.adjunto(3, CONTROL + '.json', dte(), sha1='0' * 40), self.adjunto(2, CONTROL + '.pdf'))
        self.assertEqual(self.anomalias(doc), [('sha1_no_coincide', 'dte_json')])

    def test_json_sin_campo_de_sello_se_acepta(self):
        # otras localizaciones guardan el DTE sin el sello; eso no es un error
        datos = json.loads(dte())
        del datos['selloRecepcion']
        doc = self.armar(self.adjunto(3, CONTROL + '.json', json.dumps(datos).encode()), self.adjunto(2, CONTROL + '.pdf'))
        self.assertEqual(doc['anomalias'], [])

    def test_pdf_faltante_en_disco(self):
        doc = self.armar(self.adjunto(3, CONTROL + '.json', dte()), self.adjunto(2, CONTROL + '.pdf', None))
        self.assertEqual(self.anomalias(doc), [('archivo_faltante', 'dte_pdf')])
        self.assertEqual([a['rol'] for a in doc['adjuntos']], ['dte_json'])

    def test_ambiente_de_pruebas(self):
        pruebas = dict(json.loads(dte())['identificacion'], ambiente='00')
        adjuntos = [self.adjunto(3, CONTROL + '.json', dte(identificacion=pruebas)), self.adjunto(2, CONTROL + '.pdf')]
        doc = self.armar(*adjuntos)
        self.assertEqual(self.anomalias(doc), [('ambiente_de_pruebas', None)])
        self.assertEqual(doc['adjuntos'], [])
        self.assertEqual(len(self.armar(*adjuntos, aceptar_pruebas=True)['adjuntos']), 2)

    def test_invalidacion_como_adjunto(self):
        evento = json.dumps({'identificacion': {'codigoGeneracion': 'EVENTO'},
                             'documento': {'codigoGeneracion': CODIGO}}).encode()
        adjuntos = [
            self.adjunto(3, CONTROL + '.json', dte()), self.adjunto(2, CONTROL + '.pdf'),
            self.adjunto(4, CONTROL + '.invalidacion.json', evento)]
        self.assertEqual([a['rol'] for a in self.armar(*adjuntos)['adjuntos']], ['dte_json', 'dte_pdf'])
        self.fila['estado_dte'] = nucleo.INVALIDADO
        doc = self.armar(*adjuntos)
        self.assertEqual([a['rol'] for a in doc['adjuntos']], ['dte_json', 'dte_pdf', 'invalidacion_json'])
        self.assertEqual(doc['anomalias'], [], "sin regla para el PDF de invalidación, no falta")
        self.reglas[nucleo.INVALIDACION_PDF] = nucleo.Regla(correo='{numero_control}.pdf')
        self.assertEqual(self.anomalias(self.armar(*adjuntos)), [('falta_adjunto', 'invalidacion_pdf')])

    def test_invalidacion_en_columnas(self):
        # montoIva 11.50 y la ñ sin escapar: reescribir el JSON los cambiaría
        texto = ('{"identificacion": {"fecAnula": "2026-11-30", "horAnula": "20:30:00"}, '
                 '"documento": {"codigoGeneracion": "%s", "montoIva": 11.50, "nombre": "Peña"}}' % CODIGO)
        self.fila['estado_dte'] = nucleo.INVALIDADO
        originales = [self.adjunto(3, CONTROL + '.json', dte()), self.adjunto(2, CONTROL + '.pdf')]
        evento = nucleo.adjunto_evento(texto, {'firmaElectronica': 'eyJ', 'selloRecibido': 'SELLO'}, 'reversion_json')
        self.assertTrue(evento['contenido'].decode().startswith(texto[:-1]), "el evento va sin tocar")
        datos = json.loads(evento['contenido'])
        self.assertEqual((datos['firmaElectronica'], datos['selloRecibido']), ('eyJ', 'SELLO'))
        self.fila['evento'] = evento
        doc = self.armar(*originales)
        self.assertEqual(doc['anomalias'], [])
        self.assertEqual(doc['adjuntos'][2], {
            'rol': 'invalidacion_json', 'attachment_id': None, 'ruta': '/boveda/v1/documentos/7/invalidacion',
            'nombre': CONTROL + '.invalidacion.json', 'campo': 'reversion_json',
            'sha1': hashlib.sha1(evento['contenido']).hexdigest(), 'tamano': len(evento['contenido']),
            'creado': '2026-12-01T02:30:00Z', 'descartados': 0})
        for texto_, agregados, esperado in (
            (texto, {'selloRecibido': None}, 'json_sin_sello'),
            (texto.replace(CODIGO, 'OTRO'), {}, 'codigo_generacion_distinto'),
            ('no es json', {'selloRecibido': 'SELLO'}, 'json_ilegible'),
            ('{}', {'selloRecibido': 'SELLO'}, 'json_ilegible'),
        ):
            with self.subTest(esperado=esperado):
                self.fila['evento'] = nucleo.adjunto_evento(texto_, agregados, 'reversion_json')
                self.assertEqual(self.anomalias(self.armar(*originales)), [(esperado, 'invalidacion_json')])
        for vacio in (None, '', ' '):
            self.assertIsNone(nucleo.adjunto_evento(vacio, {'selloRecibido': 'SELLO'}, 'reversion_json'))

    def test_fecha_del_evento(self):
        for identificacion, esperado in (
            ({'fecAnula': '2026-11-30', 'horAnula': '15:14:03'}, DIA),
            ({'fecEmi': '2026-11-30', 'horEmi': '15:14:03'}, DIA),
            ({'fecEmi': '2026-11-30'}, None), ({}, None), (None, None),
        ):
            evento = json.dumps({'identificacion': identificacion}).encode()
            self.assertEqual(nucleo.fecha_evento(evento), esperado, identificacion)
        for contenido in (b'x', b'[1]', b'"x"'):
            self.assertIsNone(nucleo.fecha_evento(contenido))

    # ------------------------------------------------------------------ selección
    def test_gana_el_mas_reciente_y_luego_el_mayor_id(self):
        regla = nucleo.Regla('', '*.pdf')
        viejo = self.adjunto(9, 'a.pdf', creado=datetime(2026, 1, 1))
        a, b = self.adjunto(5, 'a.pdf'), self.adjunto(6, 'a.pdf')
        self.assertEqual(nucleo.elegir([viejo, b, a], regla, {}), (b, 2))

    def test_campo_binario_reescrito(self):
        # Odoo reutiliza el adjunto del campo: solo cambia write_date
        campo = self.adjunto(1, 'pdf_report', campo='pdf_report', creado=datetime(2026, 1, 1),
                             escrito=datetime(2026, 12, 5))
        chatter = self.adjunto(2, CONTROL + '.pdf', creado=datetime(2026, 1, 1))
        elegido, _descartados = nucleo.elegir([chatter, campo], self.reglas['dte_pdf'], {'numero_control': CONTROL})
        self.assertEqual(elegido['id'], 1)

    def test_reconocer(self):
        regla = self.reglas[nucleo.DTE_PDF]
        valores = {'numero_control': CONTROL}
        self.assertTrue(regla.reconoce(self.adjunto(1, CONTROL.lower() + '.PDF'), valores))
        self.assertTrue(regla.reconoce(self.adjunto(1, 'pdf_report', campo='pdf_report'), valores))
        for nombre, campo in (('orden de compra.pdf', None), (CONTROL + '.pdf', 'invoice_pdf_report_file'),
                              (CONTROL + '.pdf.exe', None), (None, None)):
            self.assertFalse(regla.reconoce(self.adjunto(1, nombre, campo=campo), valores), nombre)
        # un adjunto de correo solo cumple los patrones de correo, y uno normal solo los normales
        correo = self.adjunto(1, CONTROL + '.pdf', correo=DIA)
        de_correo = nucleo.Regla(correo='{numero_control}.pdf')
        self.assertEqual([r.reconoce(a, valores) for r in (regla, de_correo) for a in (
            self.adjunto(1, CONTROL + '.pdf'), correo)], [True, False, False, True])
        # sin número de control, el patrón no puede degenerar en ".pdf"
        self.assertFalse(regla.reconoce(self.adjunto(1, '.pdf'), {'numero_control': ''}))

    # ------------------------------------------------------------------ parámetros y llaves
    def test_fechas(self):
        for texto in ('2026-11-30T21:14:03Z', '2026-11-30T15:14:03-06:00', '2026-11-30T21:14:03',
                      '2026-12-01T03:14:03 06:00'):
            self.assertEqual(nucleo.leer_fecha_hora(texto), DIA, texto)
        for texto in ('ayer', '30/11/2026', '2026-13-01'):
            with self.assertRaises(nucleo.ParametroInvalido):
                nucleo.leer_fecha_hora(texto)

    def test_enteros(self):
        self.assertEqual(nucleo.leer_entero('limite', '200', 1, 200), 200)
        for texto in ('0', '201', '-1', '1.5', '', 'x', '٣'):
            with self.assertRaises(nucleo.ParametroInvalido):
                nucleo.leer_entero('limite', texto, 1, 200)

    def test_llaves(self):
        llave, otra = nucleo.nueva_llave(), nucleo.nueva_llave()
        hashes = [nucleo.hash_llave(llave), False]
        self.assertTrue(nucleo.llave_valida('Bearer ' + llave, hashes))
        self.assertTrue(nucleo.llave_valida('bearer  ' + llave, [False, hashes[0]]))
        for cabecera in (None, '', 'Bearer', 'Bearer ', llave, 'Basic ' + llave, 'Bearer ' + otra,
                         'Bearer ' + hashes[0]):
            self.assertFalse(nucleo.llave_valida(cabecera, hashes), cabecera)
        self.assertFalse(nucleo.llave_valida('Bearer ' + llave, [False, False]))
