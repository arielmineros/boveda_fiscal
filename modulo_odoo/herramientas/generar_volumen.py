"""Genera DTE simulados en una base de PRUEBA para las pruebas de volumen de la fase 1.

    ASIENTOS=130000 odoo shell -d prueba_volumen --no-http < generar_volumen.py

Clona por SQL un DTE ya procesado y con su JSON y PDF, así que la base necesita sv_fe y al menos uno.
Por cada asiento crea los tres adjuntos que deja sv_fe (json_report, pdf_report y el PDF del chatter)
y el correo de emisión con sus dos adjuntos, y escribe los archivos en el filestore. Mezcla, siempre en
las mismas posiciones:
    2 %    invalidados, con su evento y su correo
    1 %    rechazados (no deben salir en el listado)
    5 %    con PDF corregido      0.1 %  sin el JSON en el filestore
KB_PDF (por defecto 1) es el tamaño de cada PDF; con 90 se parece a uno real, pero ocupa unos 12 GB.
Solo corre en bases cuyo nombre empieza por "prueba".
"""
import hashlib
import io
import json
import os
import time
import uuid
from datetime import date, timedelta

ASIENTOS = int(os.environ.get('ASIENTOS', '130000'))
KB_PDF = int(os.environ.get('KB_PDF', '1'))
LOTE = 5000

cr = env.cr  # noqa: F821 - lo define `odoo shell`
Adjunto = env['ir.attachment']  # noqa: F821
assert cr.dbname.startswith('prueba'), "solo en una base cuyo nombre empiece por 'prueba'"

cr.execute("""SELECT id, doc_json FROM account_move
               WHERE dte_estado = 'PROCESADO' AND doc_json IS NOT NULL AND control NOT LIKE 'DTE-01-SIMULADO-%' ORDER BY id LIMIT 1""")
plantilla_id, doc_json = cr.fetchone()
dte = json.loads(doc_json)


def guardar(contenido, escribir=True):
    sha1 = hashlib.sha1(contenido).hexdigest()
    fname = sha1[:2] + '/' + sha1
    if escribir:
        ruta = Adjunto._full_path(fname)
        os.makedirs(os.path.dirname(ruta), exist_ok=True)
        with open(ruta, 'wb') as f:
            f.write(contenido)
    return sha1, fname, len(contenido)


cr.execute("SELECT count(*) FROM account_move WHERE control LIKE 'DTE-01-SIMULADO-%'")
hechos = cr.fetchone()[0]
inicio, resumen = time.time(), {'invalidados': 0, 'rechazados': 0, 'corregidos': 0, 'faltantes': 0}
for desde in range(hechos, ASIENTOS, LOTE):
    cambios, archivos, correos = [], [], []
    for n in range(desde, min(desde + LOTE, ASIENTOS)):
        codigo, control = str(uuid.uuid4()).upper(), 'DTE-01-SIMULADO-%015d' % n
        emision = date(2024, 1, 1) + timedelta(days=n * 1000 // ASIENTOS)
        estado = 'INVALIDADO' if n % 50 == 7 else 'RECHAZADO' if n % 100 == 3 else 'PROCESADO'
        dte['identificacion'].update(codigoGeneracion=codigo, numeroControl=control, fecEmi=emision.isoformat())
        texto = json.dumps(dte)
        cambios.append({
            'name': 'SIM/%07d' % n, 'uuid': codigo, 'control': control, 'dte_estado': estado, 'doc_json': texto,
            'date_confirm': '%s 18:00:00' % emision, 'invoice_date': emision.isoformat(), 'date': emision.isoformat(),
            'write_date': '%s 18:00:05' % emision, 'sequence_number': n, 'access_token': None,
            'reversion_json': None, 'reversion_firmado': None, 'reversion_sello': None,
        })
        if estado == 'INVALIDADO':
            cambios[-1].update(reversion_firmado='eyJ.' + 'x' * 1500, reversion_sello='SIMULADO', reversion_json=json.dumps({
                'identificacion': {'codigoGeneracion': str(uuid.uuid4()).upper(), 'fecEmi': emision.isoformat(),
                                   'horEmi': '15:00:00'},
                'documento': {'codigoGeneracion': codigo, 'numeroControl': control}}))
        falta, corregido = n % 1000 == 11, n % 20 == 13
        contenido = json.dumps(dict(dte, documento='eyJ.' + 'x' * 2000, selloRecepcion='SIMULADO')).encode()
        pdf = b'%PDF-1.4\n' + codigo.encode() + os.urandom(KB_PDF * 1024)
        creado = '%s 18:00:05' % emision
        json_ = guardar(contenido, escribir=not falta)
        pdf_ = guardar(pdf)
        archivos.append((control, 'json_report', 'json_report', 'text/plain', json_, creado))
        archivos.append((control, 'pdf_report', 'pdf_report', 'application/pdf', pdf_, creado))
        archivos.append((control, None, control + '.pdf', 'application/pdf', pdf_, creado))
        if corregido:
            archivos.append((control, None, control + '.pdf', 'application/pdf', guardar(pdf + b'v2'),
                             '%s 20:00:00' % emision))
        correos.append((control, creado, json_, pdf_))
        if estado == 'INVALIDADO':  # 15:00 en El Salvador
            correos.append((control, '%s 21:00:04' % emision, json_, guardar(pdf + b'INVALIDADO')))
        for clave, cierto in (('invalidados', estado == 'INVALIDADO'), ('rechazados', estado == 'RECHAZADO'),
                              ('corregidos', corregido), ('faltantes', falta)):
            resumen[clave] += cierto

    cr.execute("""
        INSERT INTO account_move
        SELECT nuevo.*
          FROM (SELECT cambios || jsonb_build_object('id', nextval('account_move_id_seq')) AS cambios
                  FROM jsonb_array_elements(%s::jsonb) AS cambios) c,
               account_move m,
               LATERAL jsonb_populate_record(m, c.cambios) AS nuevo
         WHERE m.id = %s""", [json.dumps(cambios), plantilla_id])
    cr.execute("SELECT control, id FROM account_move WHERE control = ANY(%s)", [[c['control'] for c in cambios]])
    ids = dict(cr.fetchall())
    # dos correos del mismo asiento nunca tienen la misma fecha
    cr.execute("""INSERT INTO mail_message (model, res_id, message_type, date, create_date, write_date)
                  SELECT 'account.move', c.res_id, 'email_outgoing', c.fecha, c.fecha, c.fecha
                    FROM jsonb_to_recordset(%s::jsonb) AS c(res_id int, fecha timestamp)
               RETURNING res_id, to_char(date, 'YYYY-MM-DD HH24:MI:SS'), id""",
               [json.dumps([{'res_id': ids[control], 'fecha': fecha} for control, fecha, _j, _p in correos])])
    mensajes = {(res_id, fecha): id_ for res_id, fecha, id_ in cr.fetchall()}
    filas = [(nombre, 'account.move', campo, ids[control], mimetype, archivo, creado)
             for control, campo, nombre, mimetype, archivo, creado in archivos]
    for control, fecha, json_, pdf_ in correos:
        for nombre, mimetype, archivo in ((control + '.json', 'application/json', json_),
                                          (control + '.pdf', 'application/pdf', pdf_)):
            filas.append((nombre, 'mail.message', None, mensajes[ids[control], fecha], mimetype, archivo, fecha))
    datos = io.StringIO()
    for nombre, modelo, campo, res_id, mimetype, (sha1, fname, tamano), creado in filas:
        datos.write('\t'.join([nombre, modelo, campo or r'\N', str(res_id), 'binary', mimetype, sha1,
                               fname, str(tamano), creado, creado]) + '\n')
    datos.seek(0)
    cr._obj.copy_expert("""COPY ir_attachment (name, res_model, res_field, res_id, type, mimetype, checksum,
                           store_fname, file_size, create_date, write_date) FROM STDIN""", datos)
    cr.commit()
    print('%d de %d asientos, %.0f s' % (desde + len(cambios), ASIENTOS, time.time() - inicio), flush=True)
cr._cnx.autocommit = True
cr.execute('ANALYZE account_move')
cr.execute('ANALYZE ir_attachment')
cr.execute('ANALYZE mail_message')
print('Creados en esta corrida:', resumen)
