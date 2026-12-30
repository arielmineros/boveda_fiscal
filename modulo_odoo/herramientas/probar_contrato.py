#!/usr/bin/env python3
"""Recorre /boveda/v1 de un Odoo como lo hará la API central, sin escribir nada en él.

    export BOVEDA_LLAVE=...            # la llave generada en Ajustes > Bóveda Fiscal
    python3 probar_contrato.py https://odoo.cliente.com                       # en seco: solo listado
    python3 probar_contrato.py https://odoo.cliente.com --descargar 20        # y baja 20 documentos
    python3 probar_contrato.py https://odoo.cliente.com --descargar 20 --carpeta ./prueba

En seco da lo que pide la fase 0: documentos, archivos, GB, descartados y anomalías. Comprueba
además que el listado cuadra con los conteos de /info. Solo usa la biblioteca estándar.
Códigos de salida: 0 todo cuadra, 1 hubo diferencias o archivos dañados, 2 no se pudo conectar.
"""
import argparse
import collections
import hashlib
import json
import os
import pathlib
import sys
import time
import urllib.error
import urllib.parse
import urllib.request


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument('url', help="dirección del Odoo, sin /boveda")
    p.add_argument('--descargar', type=int, default=0, metavar='N', help="baja los archivos de los primeros N documentos")
    p.add_argument('--carpeta', type=pathlib.Path, help="dónde guardarlos (si no, solo se verifica el SHA-1)")
    p.add_argument('--ritmo', type=float, default=3, help="archivos por segundo como máximo (3)")
    p.add_argument('--limite', type=int, default=200, help="documentos por página (200)")
    p.add_argument('--modificado-desde', help="ISO 8601; con --adjunto-despues-de-id prueba el incremental")
    p.add_argument('--adjunto-despues-de-id', type=int)
    a = p.parse_args()
    llave = os.environ.get('BOVEDA_LLAVE')
    if not llave:
        p.error("falta la variable de entorno BOVEDA_LLAVE")

    def pedir(ruta, **parametros):
        consulta = urllib.parse.urlencode({k: v for k, v in parametros.items() if v is not None})
        url = '%s%s%s' % (a.url.rstrip('/'), ruta, '?' + consulta if consulta else '')
        peticion = urllib.request.Request(url, headers={'Authorization': 'Bearer ' + llave})
        with urllib.request.urlopen(peticion, timeout=120) as r:
            return r.read(), r.headers

    info = json.loads(pedir('/boveda/v1/info')[0])
    print("Odoo %(odoo)s, base %(base)s, módulo %(modulo)s" % info)
    print(json.dumps(info['conteos'], ensure_ascii=False, indent=2))

    cuenta, por_rol, anomalias, por_mes = (*(collections.Counter() for _ in range(3)), {})
    tiempos, fallos, cursor = [], [], 0
    while cursor is not None:
        inicio = time.monotonic()
        pagina = json.loads(pedir(
            '/boveda/v1/documentos', despues_de_id=cursor, limite=a.limite, modificado_desde=a.modificado_desde,
            adjunto_despues_de_id=a.adjunto_despues_de_id)[0])
        tiempos.append(time.monotonic() - inicio)
        for doc in pagina['documentos']:
            cuenta['documentos'] += 1
            mes = por_mes.setdefault((doc['fecha_emision'] or 'sin_fecha')[:7], {'PROCESADO': 0, 'INVALIDADO': 0})
            mes[doc['estado_dte']] += 1
            for anomalia in doc['anomalias']:
                clave = anomalia['tipo'] + (' (%s)' % anomalia['rol'] if anomalia['rol'] else '')
                anomalias[clave] += 1
                if anomalias[clave] <= 3:
                    print("  anomalía en %s (id %s): %s" % (
                        doc['move_name'], doc['move_id'], json.dumps(anomalia, ensure_ascii=False)))
            for adjunto in doc['adjuntos']:
                cuenta['archivos'] += 1
                por_rol[adjunto['rol']] += 1
                cuenta['bytes'] += adjunto['tamano'] or 0
                cuenta['descartados'] += adjunto['descartados']
                if cuenta['documentos'] <= a.descargar:
                    inicio = time.monotonic()
                    problema = descargar(pedir, doc, adjunto, a.carpeta)
                    cuenta['descargados'] += 1
                    if problema:
                        fallos.append("%s %s: %s" % (doc['numero_control'], adjunto['rol'], problema))
                    time.sleep(max(0, 1 / a.ritmo - (time.monotonic() - inicio)))
        cursor = pagina['siguiente_despues_de_id']

    print("\nListado: %(documentos)s documentos, %(archivos)s archivos, %(descartados)s descartados" % cuenta)
    print("Por rol: %s" % dict(por_rol))
    print("Tamaño: %.3f GB" % (cuenta['bytes'] / 1e9))
    print("Páginas: %d en %.1f s; primera %.0f ms, última %.0f ms, peor %.0f ms" % (
        len(tiempos), sum(tiempos), tiempos[0] * 1000, tiempos[-1] * 1000, max(tiempos) * 1000))
    print("Anomalías: %s" % (dict(anomalias) or "ninguna"))
    if a.descargar:
        print("Descargados y verificados: %d, con error: %d" % (cuenta['descargados'], len(fallos)))
    if a.modificado_desde is None and a.adjunto_despues_de_id is None:
        esperado = info['conteos']['por_mes']
        if por_mes != esperado:
            # si se emitió algo durante el recorrido es normal que difiera el mes en curso
            fallos += ["el mes %s no cuadra: /info %s, listado %s" % (m, esperado.get(m), por_mes.get(m))
                       for m in sorted(set(esperado) | set(por_mes)) if esperado.get(m) != por_mes.get(m)]
        else:
            print("Los conteos por mes y estado cuadran con /info")
    for fallo in fallos:
        print("DIFERENCIA " + fallo)
    return 1 if fallos else 0


def descargar(pedir, doc, adjunto, carpeta):
    """Baja un archivo y lo verifica. Devuelve el problema, o None."""
    contenido, cabeceras = pedir(adjunto['ruta'])
    sha1 = hashlib.sha1(contenido).hexdigest()
    if not sha1 == adjunto['sha1'] == cabeceras['X-Odoo-Checksum-Sha1']:
        return "el SHA-1 no coincide"
    if len(contenido) != adjunto['tamano']:
        return "el tamaño no coincide"
    if adjunto['rol'].endswith('_pdf') and not contenido.startswith(b'%PDF-'):
        return "no es un PDF"
    if carpeta:
        # la misma ruta lógica que usará la API: año/mes/tipo/codigo.{json,pdf}
        rol, extension = adjunto['rol'].rsplit('_', 1)
        anio, mes = (doc['fecha_emision'] or 'sin-fecha')[:7].split('-')
        nombre = '%s%s.%s' % (doc['codigo_generacion'], '.invalidacion' if rol == 'invalidacion' else '', extension)
        partes = [''.join(c for c in parte if c.isalnum() or c in '-_.').lstrip('.') or 'x'
                  for parte in (anio, mes, doc['tipo_dte'] or 'sin-tipo', nombre)]
        destino = carpeta.joinpath(*partes)
        destino.parent.mkdir(parents=True, exist_ok=True)
        destino.write_bytes(contenido)
    return None


if __name__ == '__main__':
    try:
        sys.exit(main())
    except urllib.error.HTTPError as e:
        print("HTTP %s: %s" % (e.code, e.read().decode(errors='replace')[:500]), file=sys.stderr)
    except OSError as e:
        print("No se pudo conectar: %s" % e, file=sys.stderr)
    sys.exit(2)
