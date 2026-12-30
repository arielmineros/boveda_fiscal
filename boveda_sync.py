#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
boveda_sync.py - Respaldo de documentos fiscales de Odoo (adjuntos JSON y PDF
de account.move) hacia la bóveda central en Amazon S3.

Por cada account.move y por cada tipo (json / pdf) se toma SOLO el adjunto más
reciente (create_date DESC, id DESC). Si el mismo documento se envió varias veces
por correo, solo se respalda la última versión generada.

Ruta en S3:  [prefijo_raiz/]<cliente>/<año>/<mes>/<tipo>/<nombre del documento>

Modos:
  diagnostico  Solo lee Odoo y muestra qué encontraría (no lee archivos ni toca S3).
  historico    Carga completa, por lotes. Cada corrida avanza un cursor por id de
               asiento y se detiene limpiamente al cerrar la ventana horaria o al
               llegar a un tope (--max-docs / --max-mb / --max-minutos). La siguiente
               corrida continúa donde quedó, hasta que no quede nada por subir.
  incremental  Solo documentos nuevos o cambiados desde la última ejecución exitosa.
  auto         Histórico mientras no esté completo; después, incremental. Es el modo
               que usa el timer de systemd.
  verificar    Compara Odoo vs estado local (y vs S3 si el rol puede leer metadatos).
  estado       Imprime el progreso (JSON) sin conectarse a Odoo ni a S3.

Opciones clave:
  --dry-run    Hace todo (lee archivos, calcula hashes, arma rutas) pero NO sube nada
               ni modifica el estado local.
  --limite N   Prueba: procesa solo los N primeros documentos, sin usar ni mover el
               cursor del histórico.

Ventana y topes: sección [lotes] del .ini, sobrescrita por la programación que
envía la API (sección [programacion]) y, al final, por las opciones de línea de
comandos.

Idempotencia: se guarda en un SQLite local el SHA-256 y la ruta de cada documento
subido. Si el contenido no cambió, no se vuelve a subir. Si el estado local se pierde
y el rol tiene s3:GetObject sobre su prefijo, se consulta el SHA-256 guardado en los
metadatos del objeto en S3 antes de re-subir.

Requisitos: Python 3.9+, boto3, psycopg2 (o psycopg2-binary), tzdata.
"""

import argparse
import base64
import collections
import concurrent.futures as cf
import configparser
import csv
import datetime as dt
import fcntl
import hashlib
import json
import logging
import os
import re
import signal
import sqlite3
import sys
import tempfile
import threading
import time
import types
import unicodedata
import urllib.parse
import urllib.request
import uuid

try:
    from zoneinfo import ZoneInfo, ZoneInfoNotFoundError
except ImportError:  # pragma: no cover
    sys.exit("Se requiere Python 3.9+ (zoneinfo)")

try:
    import boto3
    from botocore.config import Config as BotoConfig
    from botocore.exceptions import BotoCoreError, ClientError
except ImportError:  # pragma: no cover
    sys.exit("Falta boto3: pip install boto3")

try:
    import psycopg2
    import psycopg2.extras
except ImportError:  # pragma: no cover
    sys.exit("Falta psycopg2: pip install psycopg2-binary")

VERSION = "1.1.0"
LOG = logging.getLogger("boveda")

# Códigos de salida
EXIT_OK = 0
EXIT_CON_ERRORES = 2
EXIT_CONFIG = 3
EXIT_BLOQUEADO = 4


# --------------------------------------------------------------------------- #
# Configuración
# --------------------------------------------------------------------------- #
def _bool(v, default=False):
    if v is None or str(v).strip() == "":
        return default
    return str(v).strip().lower() in ("1", "true", "si", "sí", "yes", "on")


def cargar_config(ruta):
    cp = configparser.ConfigParser(interpolation=None)
    if not cp.read(ruta, encoding="utf-8"):
        raise SystemExit(f"No se pudo leer el archivo de configuración: {ruta}")

    def g(sec, key, default=None):
        return cp.get(sec, key, fallback=default)

    cfg = {
        "cliente": (g("cliente", "codigo") or "").strip(),
        "db": {
            "host": g("odoo_db", "host", "127.0.0.1"),
            "port": int(g("odoo_db", "port", "5432")),
            "dbname": g("odoo_db", "dbname"),
            "user": g("odoo_db", "user"),
            "password": os.environ.get("BOVEDA_DB_PASSWORD") or g("odoo_db", "password", ""),
            "sslmode": g("odoo_db", "sslmode", "prefer"),
        },
        "filestore_dir": g("odoo", "filestore_dir"),
        "solo_publicados": _bool(g("odoo", "solo_publicados"), True),
        "tipos_movimiento": [t.strip() for t in (g("odoo", "tipos_movimiento", "") or "").split(",") if t.strip()],
        "incluir_adjuntos_de_campo": _bool(g("odoo", "incluir_adjuntos_de_campo"), False),
        "s3": {
            "bucket": g("s3", "bucket"),
            "region": g("s3", "region", "us-east-1"),
            "prefijo_raiz": (g("s3", "prefijo_raiz", "") or "").strip().strip("/"),
            "role_arn": (g("s3", "role_arn", "") or "").strip(),
            "storage_class": (g("s3", "storage_class", "") or "").strip(),
            "subir_bitacora": _bool(g("s3", "subir_bitacora"), True),
            "consultar_s3_si_no_hay_estado": _bool(g("s3", "consultar_s3_si_no_hay_estado"), True),
        },
        "estado_db": g("local", "estado_db", "/var/lib/boveda-fiscal/estado.sqlite3"),
        "log_dir": g("local", "log_dir", "/var/log/boveda-fiscal"),
        "reportes_dir": g("local", "reportes_dir", "/var/lib/boveda-fiscal/reportes"),
        "traslape_horas": int(g("local", "traslape_horas", "48")),
    }
    dir_estado = os.path.dirname(os.path.abspath(cfg["estado_db"]))
    cfg["progreso_json"] = g("local", "progreso_json", "") or os.path.join(dir_estado, "progreso.json")
    cfg["lotes"] = {
        "ventana_inicio": (g("lotes", "ventana_inicio", "") or "").strip(),
        "ventana_fin": (g("lotes", "ventana_fin", "") or "").strip(),
        "zona_horaria": (g("lotes", "zona_horaria", "America/El_Salvador") or "").strip(),
        "ventana_aplica_a": (g("lotes", "ventana_aplica_a", "historico") or "historico").strip(),
        "max_docs": g("lotes", "max_docs", "0"),
        "max_mb": g("lotes", "max_mb", "0"),
        "max_minutos": g("lotes", "max_minutos", "0"),
        "hilos": g("lotes", "hilos", "4"),
        "tamano_pagina": g("lotes", "tamano_pagina", "500"),
        "multipart_umbral_mb": g("lotes", "multipart_umbral_mb", "16"),
        "multipart_parte_mb": g("lotes", "multipart_parte_mb", "8"),
        "pausado": g("lotes", "pausado", "false"),
    }
    cfg["programacion"] = {
        "url": (g("programacion", "url", "") or "").strip(),
        "progreso_url": (g("programacion", "progreso_url", "") or "").strip(),
        "token_env": (g("programacion", "token_env", "BOVEDA_API_TOKEN") or "").strip(),
        "timeout": int(g("programacion", "timeout_segundos", "10")),
        "archivo": g("programacion", "archivo", "") or os.path.join(dir_estado, "programacion.json"),
    }

    faltan = []
    if not re.fullmatch(r"[a-z0-9][a-z0-9_-]{1,62}", cfg["cliente"]):
        faltan.append("cliente.codigo (minúsculas, números, - o _)")
    for k in ("dbname", "user"):
        if not cfg["db"][k]:
            faltan.append(f"odoo_db.{k}")
    if not cfg["filestore_dir"]:
        faltan.append("odoo.filestore_dir")
    if not cfg["s3"]["bucket"]:
        faltan.append("s3.bucket")
    if faltan:
        raise SystemExit("Configuración incompleta: " + ", ".join(faltan))
    try:
        cfg["lotes"] = validar_lotes(cfg["lotes"])
    except ValueError as e:
        raise SystemExit(f"Configuración [lotes] inválida: {e}")
    return cfg


# --------------------------------------------------------------------------- #
# Programación de lotes (ventana horaria y topes)
# --------------------------------------------------------------------------- #
# Claves que la API puede fijar (GET programacion.url o archivo programacion.json).
CLAVES_PROGRAMABLES = ("ventana_inicio", "ventana_fin", "zona_horaria", "ventana_aplica_a", "max_docs",
                       "max_mb", "max_minutos", "hilos", "tamano_pagina", "multipart_umbral_mb",
                       "multipart_parte_mb", "pausado")


def _hora(v):
    """'22:00' -> time(22, 0). Vacío -> None."""
    v = str(v or "").strip()
    if not v:
        return None
    m = re.fullmatch(r"([01]?\d|2[0-3]):([0-5]\d)", v)
    if not m:
        raise ValueError(f"hora inválida '{v}' (use HH:MM, 24 h)")
    return dt.time(int(m.group(1)), int(m.group(2)))


def validar_lotes(d):
    """Normaliza tipos y valida. Lanza ValueError con un mensaje claro."""
    r = dict(d)

    def num(k, tipo, minimo=0, maximo=None):
        try:
            v = tipo(r.get(k) if r.get(k) not in (None, "") else 0)
        except (TypeError, ValueError):
            raise ValueError(f"{k} debe ser numérico")
        if v < minimo or (maximo is not None and v > maximo):
            raise ValueError(f"{k} fuera de rango ({minimo}..{maximo if maximo is not None else '∞'})")
        return v

    r["ventana_inicio"] = str(r.get("ventana_inicio") or "").strip()
    r["ventana_fin"] = str(r.get("ventana_fin") or "").strip()
    _hora(r["ventana_inicio"]), _hora(r["ventana_fin"])
    if bool(r["ventana_inicio"]) != bool(r["ventana_fin"]):
        raise ValueError("ventana_inicio y ventana_fin van juntas (o ambas vacías = sin ventana)")
    r["zona_horaria"] = str(r.get("zona_horaria") or "UTC").strip()
    try:
        ZoneInfo(r["zona_horaria"])
    except (ZoneInfoNotFoundError, ValueError):
        raise ValueError(f"zona_horaria desconocida '{r['zona_horaria']}' (ej. America/El_Salvador)")
    r["ventana_aplica_a"] = str(r.get("ventana_aplica_a") or "historico").strip()
    if r["ventana_aplica_a"] not in ("historico", "todos"):
        raise ValueError("ventana_aplica_a debe ser 'historico' o 'todos'")
    r["max_docs"] = num("max_docs", int)
    r["max_mb"] = num("max_mb", float)
    r["max_minutos"] = num("max_minutos", int)
    r["hilos"] = num("hilos", int, 1, 16)
    r["tamano_pagina"] = num("tamano_pagina", int, 50, 5000)
    r["multipart_parte_mb"] = num("multipart_parte_mb", int, 5, 512)  # S3 exige partes de 5 MiB o más
    r["multipart_umbral_mb"] = num("multipart_umbral_mb", int, r["multipart_parte_mb"], 5000)
    r["pausado"] = r.get("pausado") if isinstance(r.get("pausado"), bool) else _bool(r.get("pausado"))
    return r


def escribir_json_atomico(ruta, datos):
    d = os.path.dirname(os.path.abspath(ruta))
    os.makedirs(d, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=d, prefix=".tmp_", suffix=".json")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(datos, f, ensure_ascii=False, indent=2, default=str)
    os.chmod(tmp, 0o640)
    os.replace(tmp, ruta)


def _peticion_api(cfg, url, cuerpo=None):
    hdr = {"Accept": "application/json", "User-Agent": f"boveda_sync/{VERSION}"}
    tok = os.environ.get(cfg["programacion"]["token_env"] or "")
    if tok:
        hdr["Authorization"] = f"Bearer {tok}"
    data = None
    if cuerpo is not None:
        data = json.dumps(cuerpo, ensure_ascii=False, default=str).encode("utf-8")
        hdr["Content-Type"] = "application/json"
    req = urllib.request.Request(url, data=data, headers=hdr, method="POST" if data is not None else "GET")
    with urllib.request.urlopen(req, timeout=cfg["programacion"]["timeout"]) as r:
        txt = r.read().decode("utf-8")
    return json.loads(txt) if txt.strip() else None


def resolver_programacion(cfg, args, consultar_api=True):
    """Combina: [lotes] del .ini  <  programación de la API (o su última copia)  <  línea de comandos.

    La API responde (GET programacion.url) un JSON con cualquiera de CLAVES_PROGRAMABLES, p. ej.
    {"ventana_inicio": "22:00", "ventana_fin": "05:00", "max_docs": 40000, "pausado": false}.
    Se guarda una copia en programacion.archivo para usarla si la API no responde.
    """
    pr = cfg["programacion"]
    remoto, origen = None, "config"
    if consultar_api and pr["url"]:
        try:
            remoto = _peticion_api(cfg, pr["url"])
            if not isinstance(remoto, dict):
                raise ValueError("la respuesta no es un objeto JSON")
            remoto = remoto.get("programacion", remoto)
            escribir_json_atomico(pr["archivo"], {"obtenido_en": dt.datetime.now(dt.timezone.utc).isoformat(),
                                                  "url": pr["url"], "programacion": remoto})
            origen = "api"
        except Exception as e:
            LOG.warning("No se pudo leer la programación de la API (%s); se usa la última copia local si existe.", e)
            remoto = None
    if remoto is None and os.path.isfile(pr["archivo"]):
        try:
            with open(pr["archivo"], encoding="utf-8") as f:
                d = json.load(f)
            remoto = d.get("programacion", d) if isinstance(d, dict) else None
            origen = "archivo"
        except (OSError, ValueError) as e:
            LOG.warning("No se pudo leer %s: %s", pr["archivo"], e)

    base = dict(cfg["lotes"])
    combinado = dict(base)
    if remoto:
        extra = sorted(set(remoto) - set(CLAVES_PROGRAMABLES))
        if extra:
            LOG.warning("Programación: se ignoran claves desconocidas %s", extra)
        combinado.update({k: remoto[k] for k in CLAVES_PROGRAMABLES if k in remoto})
        try:
            combinado = validar_lotes(combinado)
        except ValueError as e:
            LOG.error("Programación recibida inválida (%s); se usa la del archivo .ini.", e)
            combinado, origen = base, "config"

    # Línea de comandos (gana sobre todo)
    if getattr(args, "ventana", None) is not None:
        v = args.ventana.strip().lower()
        if v in ("", "no", "ninguna"):
            combinado["ventana_inicio"] = combinado["ventana_fin"] = ""
        else:
            partes = v.split("-")
            if len(partes) != 2:
                raise SystemExit("--ventana debe ser HH:MM-HH:MM (ej. 22:00-05:00) o 'ninguna'")
            combinado["ventana_inicio"], combinado["ventana_fin"] = partes
    for k in ("zona_horaria", "max_docs", "max_mb", "max_minutos", "hilos"):
        if getattr(args, k, None) is not None:
            combinado[k] = getattr(args, k)
    try:
        combinado = validar_lotes(combinado)
    except ValueError as e:
        raise SystemExit(f"Opciones de lote inválidas: {e}")
    return combinado, origen


_DESFASE_RELOJ = dt.timedelta(0)  # solo para pruebas (--ahora)


def ahora_utc():
    return dt.datetime.now(dt.timezone.utc) + _DESFASE_RELOJ


class Ventana:
    """Ventana diaria [inicio, fin) en una zona horaria. Si fin < inicio, cruza la medianoche."""

    def __init__(self, inicio, fin, zona):
        self.inicio, self.fin = _hora(inicio), _hora(fin)
        self.tz = ZoneInfo(zona or "UTC")
        self.texto = f"{inicio}-{fin} {zona}" if self.definida else "sin ventana"

    @property
    def definida(self):
        return self.inicio is not None and self.fin is not None and self.inicio != self.fin

    def estado(self, ahora):
        """-> (dentro, cierre, proxima_apertura). Sin ventana: siempre dentro y sin cierre."""
        if not self.definida:
            return True, None, None
        loc = ahora.astimezone(self.tz)
        hoy, t, s, e = loc.date(), loc.time(), self.inicio, self.fin
        dia = dt.timedelta(days=1)

        def en(fecha, hora):
            return dt.datetime.combine(fecha, hora, tzinfo=self.tz)

        if s < e:
            if s <= t < e:
                return True, en(hoy, e), None
            return False, None, en(hoy, s) if t < s else en(hoy + dia, s)
        if t >= s:
            return True, en(hoy + dia, e), None
        if t < e:
            return True, en(hoy, e), None
        return False, None, en(hoy, s)


DETENER = threading.Event()  # SIGTERM / SIGINT: terminar lo que está en curso y salir limpio


class Limites:
    """Decide cuándo cortar el lote. Solo se consulta entre asientos, nunca a mitad de uno."""

    def __init__(self, lotes, ventana, aplicar_ventana, inicio):
        self.max_docs = lotes["max_docs"]
        self.max_bytes = int(lotes["max_mb"] * 1024 * 1024)
        self.plazo, self.motivo_plazo = None, None
        if lotes["max_minutos"]:
            self.plazo, self.motivo_plazo = inicio + dt.timedelta(minutes=lotes["max_minutos"]), "max_minutos"
        if aplicar_ventana:
            _, cierre, _ = ventana.estado(inicio)
            if cierre and (self.plazo is None or cierre < self.plazo):
                self.plazo, self.motivo_plazo = cierre, "fin_de_ventana"

    def agotado(self, docs, bytes_):
        if DETENER.is_set():
            return "senal_de_parada"
        if self.max_docs and docs >= self.max_docs:
            return "max_docs"
        if self.max_bytes and bytes_ >= self.max_bytes:
            return "max_mb"
        if self.plazo and ahora_utc() >= self.plazo:
            return self.motivo_plazo
        return None


def configurar_logs(cfg, run_id, verbose, salida=None):
    LOG.setLevel(logging.DEBUG if verbose else logging.INFO)
    fmt = logging.Formatter("%(asctime)s %(levelname)s [" + run_id[:8] + "] %(message)s")
    sh = logging.StreamHandler(salida or sys.stdout)
    sh.setFormatter(fmt)
    LOG.addHandler(sh)
    try:
        os.makedirs(cfg["log_dir"], exist_ok=True)
        fh = logging.FileHandler(os.path.join(cfg["log_dir"], "boveda_sync.log"), encoding="utf-8")
        fh.setFormatter(fmt)
        LOG.addHandler(fh)
    except OSError as e:
        LOG.warning("No se pudo abrir el archivo de bitácora en %s: %s", cfg["log_dir"], e)


# --------------------------------------------------------------------------- #
# Estado local (SQLite)
# --------------------------------------------------------------------------- #
ESQUEMA = """
CREATE TABLE IF NOT EXISTS documentos (
    move_id        INTEGER NOT NULL,
    doc_tipo       TEXT    NOT NULL,
    attachment_id  INTEGER NOT NULL,
    odoo_checksum  TEXT,
    sha256         TEXT    NOT NULL,
    tamano         INTEGER NOT NULL,
    s3_key         TEXT    NOT NULL,
    s3_version_id  TEXT,
    subido_en      TEXT    NOT NULL,
    PRIMARY KEY (move_id, doc_tipo)
);
CREATE TABLE IF NOT EXISTS llaves (
    s3_key   TEXT PRIMARY KEY,
    move_id  INTEGER NOT NULL,
    doc_tipo TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS meta (k TEXT PRIMARY KEY, v TEXT);
CREATE TABLE IF NOT EXISTS errores_pendientes (
    move_id INTEGER NOT NULL, doc_tipo TEXT NOT NULL, detalle TEXT, intentos INTEGER NOT NULL,
    primer_error TEXT NOT NULL, ultimo_error TEXT NOT NULL,
    PRIMARY KEY (move_id, doc_tipo)
);
CREATE TABLE IF NOT EXISTS ejecuciones (
    run_id TEXT PRIMARY KEY, modo TEXT, dry_run INTEGER,
    inicio TEXT, fin TEXT, resumen TEXT
);
"""


class Estado:
    def __init__(self, ruta):
        d = os.path.dirname(os.path.abspath(ruta))
        os.makedirs(d, exist_ok=True)
        self.ruta = ruta
        self.con = sqlite3.connect(ruta)
        self.con.executescript(ESQUEMA)
        self.con.commit()

    def doc(self, move_id, doc_tipo):
        r = self.con.execute(
            "SELECT attachment_id, odoo_checksum, sha256, s3_key, s3_version_id FROM documentos "
            "WHERE move_id=? AND doc_tipo=?", (move_id, doc_tipo)).fetchone()
        if not r:
            return None
        return dict(zip(("attachment_id", "odoo_checksum", "sha256", "s3_key", "s3_version_id"), r))

    def dueno_llave(self, key):
        r = self.con.execute("SELECT move_id, doc_tipo FROM llaves WHERE s3_key=?", (key,)).fetchone()
        return tuple(r) if r else None

    def guardar(self, c, sha256, tamano, key, version_id):
        ahora = dt.datetime.now(dt.timezone.utc).isoformat()
        self.con.execute(
            "INSERT INTO documentos VALUES (?,?,?,?,?,?,?,?,?) "
            "ON CONFLICT(move_id, doc_tipo) DO UPDATE SET attachment_id=excluded.attachment_id, "
            "odoo_checksum=excluded.odoo_checksum, sha256=excluded.sha256, tamano=excluded.tamano, "
            "s3_key=excluded.s3_key, s3_version_id=excluded.s3_version_id, subido_en=excluded.subido_en",
            (c["move_id"], c["doc_tipo"], c["attachment_id"], c.get("checksum"), sha256, tamano,
             key, version_id, ahora))
        self.con.execute("INSERT OR IGNORE INTO llaves VALUES (?,?,?)", (key, c["move_id"], c["doc_tipo"]))
        self.con.commit()

    def get_meta(self, k):
        r = self.con.execute("SELECT v FROM meta WHERE k=?", (k,)).fetchone()
        return r[0] if r else None

    def set_meta(self, k, v):
        self.con.execute("INSERT INTO meta VALUES (?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v", (k, v))
        self.con.commit()

    def get_json(self, k):
        v = self.get_meta(k)
        return json.loads(v) if v else None

    def set_json(self, k, v):
        self.set_meta(k, json.dumps(v, ensure_ascii=False, default=str))

    def registrar_error(self, move_id, doc_tipo, detalle):
        ahora = dt.datetime.now(dt.timezone.utc).isoformat()
        self.con.execute(
            "INSERT INTO errores_pendientes VALUES (?,?,?,1,?,?) ON CONFLICT(move_id, doc_tipo) DO UPDATE SET "
            "detalle=excluded.detalle, intentos=intentos+1, ultimo_error=excluded.ultimo_error",
            (move_id, doc_tipo, detalle, ahora, ahora))
        self.con.commit()

    def quitar_error(self, move_id, doc_tipo):
        cur = self.con.execute("DELETE FROM errores_pendientes WHERE move_id=? AND doc_tipo=?", (move_id, doc_tipo))
        if cur.rowcount:
            self.con.commit()

    def moves_con_error(self):
        return sorted({r[0] for r in self.con.execute("SELECT move_id FROM errores_pendientes")})

    def conteo_errores(self):
        return self.con.execute("SELECT count(*) FROM errores_pendientes").fetchone()[0]

    def registrar_ejecucion(self, run_id, modo, dry_run, inicio, fin, resumen):
        self.con.execute("INSERT OR REPLACE INTO ejecuciones VALUES (?,?,?,?,?,?)",
                         (run_id, modo, int(dry_run), inicio, fin, json.dumps(resumen, ensure_ascii=False)))
        self.con.commit()

    def todos(self):
        cur = self.con.execute("SELECT move_id, doc_tipo, attachment_id, sha256, tamano, s3_key, s3_version_id "
                               "FROM documentos")
        cols = ("move_id", "doc_tipo", "attachment_id", "sha256", "tamano", "s3_key", "s3_version_id")
        for r in cur:
            yield dict(zip(cols, r))


# --------------------------------------------------------------------------- #
# Odoo (PostgreSQL)
# --------------------------------------------------------------------------- #
def conectar_db(cfg):
    con = psycopg2.connect(connect_timeout=15, application_name="boveda_sync", **cfg["db"])
    con.set_session(readonly=True)
    return con


def columnas(con, tabla):
    with con.cursor() as cur:
        cur.execute("SELECT column_name FROM information_schema.columns "
                    "WHERE table_schema = current_schema() AND table_name = %s", (tabla,))
        return {r[0] for r in cur.fetchall()}


def construir_consulta(cfg, cols_move, cols_att, desde=None, solo_moves=None, reintentar=None):
    """Arma la consulta según las columnas que existan (versión de Odoo desconocida).

    Siempre filtra m.id > %(despues_de)s (0 por defecto) para poder paginar por id de asiento.
    solo_moves: lista de ids (pasada de reintentos). reintentar: ids que el incremental
    revisa además de los cambiados (documentos que fallaron antes).
    """
    faltan = {"id", "name", "res_model", "res_id", "mimetype", "store_fname", "create_date"} - cols_att
    if faltan:
        raise SystemExit(f"ir_attachment no tiene las columnas esperadas: {sorted(faltan)}")
    if not cols_move:
        raise SystemExit("No existe la tabla account_move (¿Odoo anterior a la v13? Ver README).")

    fecha = "COALESCE(m.invoice_date, m.date)" if "invoice_date" in cols_move else "m.date"
    col_tipo = "move_type" if "move_type" in cols_move else ("type" if "type" in cols_move else None)
    tipo_mov = f"m.{col_tipo}" if col_tipo else "NULL::varchar"
    estado = "m.state" if "state" in cols_move else "NULL::varchar"
    checksum = "a.checksum" if "checksum" in cols_att else "NULL::varchar"
    file_size = "a.file_size" if "file_size" in cols_att else "NULL::integer"
    write_date = "a.write_date" if "write_date" in cols_att else "a.create_date"

    filtros_a = ["a.res_model = 'account.move'", "a.res_id IS NOT NULL", "m.id > %(despues_de)s"]
    if "type" in cols_att:
        filtros_a.append("COALESCE(a.type, 'binary') = 'binary'")
    if "res_field" in cols_att and not cfg["incluir_adjuntos_de_campo"]:
        filtros_a.append("a.res_field IS NULL")

    params = {"json_like": "%.json", "pdf_like": "%.pdf", "despues_de": 0}
    filtros_c = ["doc_tipo IS NOT NULL"]
    if cfg["solo_publicados"] and "state" in cols_move:
        filtros_c.append("estado = 'posted'")
    if cfg["tipos_movimiento"] and col_tipo:
        filtros_c.append("move_type = ANY(%(tipos)s)")
        params["tipos"] = cfg["tipos_movimiento"]
    if desde is not None:
        # Movimientos con algún adjunto nuevo/modificado, o cuyo asiento cambió
        # (p. ej. pasó a 'posted') desde la marca de agua.
        cond_mov = "OR m2.write_date >= %(desde)s" if "write_date" in cols_move else ""
        cond_reint = "OR move_id = ANY(%(reintentar)s)" if reintentar else ""
        filtros_c.append(f"""(move_id IN (
            SELECT a2.res_id FROM ir_attachment a2
             WHERE a2.res_model = 'account.move'
               AND (a2.create_date >= %(desde)s OR {write_date.replace('a.', 'a2.')} >= %(desde)s)
            UNION
            SELECT m2.id FROM account_move m2 WHERE FALSE {cond_mov}) {cond_reint})""")
        params["desde"] = desde
        if reintentar:
            params["reintentar"] = list(reintentar)
    if solo_moves is not None:
        filtros_a.append("m.id = ANY(%(solo_moves)s)")
        params["solo_moves"] = list(solo_moves)

    sql = f"""
    WITH cand AS (
        SELECT a.id            AS attachment_id,
               a.name          AS nombre,
               a.mimetype      AS mimetype,
               a.store_fname   AS store_fname,
               {checksum}      AS checksum,
               {file_size}     AS file_size,
               a.create_date   AS create_date,
               m.id            AS move_id,
               m.name          AS move_name,
               {fecha}         AS fecha_doc,
               {tipo_mov}      AS move_type,
               {estado}        AS estado,
               CASE
                 WHEN lower(COALESCE(a.mimetype, '')) LIKE '%%json%%'
                      OR lower(COALESCE(a.name, '')) LIKE %(json_like)s THEN 'json'
                 WHEN lower(COALESCE(a.mimetype, '')) = 'application/pdf'
                      OR lower(COALESCE(a.name, '')) LIKE %(pdf_like)s THEN 'pdf'
               END             AS doc_tipo
          FROM ir_attachment a
          JOIN account_move m ON m.id = a.res_id
         WHERE {' AND '.join(filtros_a)}
    )
    SELECT DISTINCT ON (move_id, doc_tipo) *
      FROM cand
     WHERE {' AND '.join(filtros_c)}
     ORDER BY move_id, doc_tipo, create_date DESC, attachment_id DESC
    """
    return sql, params


def candidatos(con, sql, params, limite=None):
    """Itera con cursor del lado del servidor (no carga 15 GB en memoria)."""
    if limite:
        sql = f"SELECT * FROM ({sql}) q LIMIT {int(limite)}"
    with con.cursor(name="boveda_cand", cursor_factory=psycopg2.extras.RealDictCursor) as cur:
        cur.itersize = 2000
        cur.execute(sql, params)
        for row in cur:
            yield dict(row)


def candidatos_paginados(con, sql, params, despues_de=0, pagina=500, limite=None):
    """Recorre por id de asiento en páginas, cada una en su propia transacción corta.

    No deja una transacción abierta en Odoo durante horas (no frena el VACUUM) y nunca
    parte un asiento entre dos páginas, así el cursor siempre cae en un límite de asiento.
    """
    entregados = 0
    while True:
        n = pagina
        with con.cursor(cursor_factory=psycopg2.extras.RealDictCursor) as cur:
            cur.execute(f"SELECT * FROM ({sql}) q ORDER BY move_id, doc_tipo LIMIT %(_pagina)s",
                        dict(params, despues_de=despues_de, _pagina=n))
            filas = [dict(r) for r in cur.fetchall()]
        con.rollback()  # cierra la transacción de solo lectura
        if not filas:
            return
        lleno = len(filas) == n
        if lleno and filas[0]["move_id"] != filas[-1]["move_id"]:
            ultimo = filas[-1]["move_id"]
            filas = [f for f in filas if f["move_id"] != ultimo]  # vuelve en la próxima página
        for f in filas:
            yield f
            entregados += 1
            if limite and entregados >= limite:
                return
        if not lleno:
            return
        despues_de = filas[-1]["move_id"]


def contar_pendientes(con, sql, params, despues_de=0):
    with con.cursor() as cur:
        cur.execute(f"SELECT count(*), COALESCE(sum(file_size), 0) FROM ({sql}) q",
                    dict(params, despues_de=despues_de))
        n, b = cur.fetchone()
    con.rollback()
    return int(n), int(b or 0)


def ahora_db(con):
    with con.cursor() as cur:
        cur.execute("SELECT now()")
        return cur.fetchone()[0]


# --------------------------------------------------------------------------- #
# Lectura de contenido
# --------------------------------------------------------------------------- #
class ErrorContenido(Exception):
    pass


BLOQUE_LECTURA = 1024 * 1024


class Contenido:
    """Contenido de un adjunto. Si es grande y está en disco, data es None y se lee por partes."""
    __slots__ = ("data", "ruta", "tamano", "sha256", "origen", "sha1_ok")


def leer_contenido(con_hilo, cfg, c, umbral_bytes=None):
    """Lee del filestore (o de db_datas) y calcula SHA-256; compara con el SHA-1 de Odoo.

    con_hilo: función que devuelve una conexión a Postgres propia del hilo (solo para db_datas).
    Si el archivo del filestore mide umbral_bytes o más, no se carga en memoria: se calculan los
    hashes leyendo por bloques y la subida será multipart desde el disco.
    """
    r = Contenido()
    r.data, r.ruta = None, None
    chk = c.get("checksum")
    if c.get("store_fname"):
        base = os.path.realpath(cfg["filestore_dir"])
        ruta = os.path.realpath(os.path.join(base, c["store_fname"]))
        if not ruta.startswith(base + os.sep):
            raise ErrorContenido(f"store_fname fuera del filestore: {c['store_fname']}")
        if not os.path.isfile(ruta):
            raise ErrorContenido(f"archivo no encontrado en filestore: {ruta}")
        r.origen, r.ruta = "filestore", ruta
        if umbral_bytes and os.path.getsize(ruta) >= umbral_bytes:
            h1, h256, n = hashlib.sha1(), hashlib.sha256(), 0
            with open(ruta, "rb") as f:
                for bloque in iter(lambda: f.read(BLOQUE_LECTURA), b""):
                    h1.update(bloque)
                    h256.update(bloque)
                    n += len(bloque)
            r.tamano, r.sha256 = n, h256.hexdigest()
            r.sha1_ok = None if not chk else (h1.hexdigest() == chk)
            return r
        with open(ruta, "rb") as f:
            data = f.read()
    else:
        with con_hilo().cursor() as cur:
            cur.execute("SELECT db_datas FROM ir_attachment WHERE id = %s", (c["attachment_id"],))
            fila = cur.fetchone()
        if not fila or fila[0] is None:
            raise ErrorContenido("sin store_fname ni db_datas")
        data = bytes(fila[0])
        r.origen = "db_datas"

    r.sha1_ok = None
    if chk:
        r.sha1_ok = hashlib.sha1(data).hexdigest() == chk
        if not r.sha1_ok and r.origen == "db_datas":
            # Versiones antiguas guardaban base64 dentro de db_datas.
            try:
                dec = base64.b64decode(data, validate=True)
                if hashlib.sha1(dec).hexdigest() == chk:
                    data, r.origen, r.sha1_ok = dec, r.origen + "_b64", True
            except Exception:
                pass
    r.data, r.tamano, r.sha256 = data, len(data), hashlib.sha256(data).hexdigest()
    return r


# --------------------------------------------------------------------------- #
# Rutas S3
# --------------------------------------------------------------------------- #
def limpiar_nombre(nombre, max_len=180):
    s = unicodedata.normalize("NFKD", nombre or "").encode("ascii", "ignore").decode("ascii")
    s = re.sub(r"[^A-Za-z0-9._-]+", "_", s).strip("._")
    s = re.sub(r"_+", "_", s)
    if len(s) > max_len:
        raiz, ext = os.path.splitext(s)
        s = raiz[: max_len - len(ext)] + ext
    return s or "documento"


def construir_llave(cfg, c, estado, reservadas):
    fecha = c.get("fecha_doc") or c.get("create_date")
    if isinstance(fecha, dt.datetime):
        fecha = fecha.date()
    nombre = limpiar_nombre(c.get("nombre") or c.get("move_name"))
    ext = "." + c["doc_tipo"]
    if not nombre.lower().endswith(ext):
        nombre += ext
    partes = [p for p in (cfg["s3"]["prefijo_raiz"], cfg["cliente"], f"{fecha.year:04d}",
                          f"{fecha.month:02d}", c["doc_tipo"]) if p]
    base = "/".join(partes) + "/"
    key = base + nombre
    yo = (c["move_id"], c["doc_tipo"])
    dueno = estado.dueno_llave(key) or reservadas.get(key)
    if dueno and tuple(dueno) != yo:
        # Otro documento ya usa ese nombre: se agrega el id del asiento para no pisarlo.
        raiz, e = os.path.splitext(nombre)
        key = f"{base}{raiz}__m{c['move_id']}{e}"
    reservadas[key] = yo
    return key


def _meta(v):
    return urllib.parse.quote(str(v if v is not None else ""), safe=" -_.:/@")[:1024]


# --------------------------------------------------------------------------- #
# S3
# --------------------------------------------------------------------------- #
def cliente_s3(cfg, hilos=4):
    bc = BotoConfig(region_name=cfg["s3"]["region"], retries={"max_attempts": 10, "mode": "standard"},
                    max_pool_connections=max(10, hilos * 2))
    if cfg["s3"]["role_arn"]:
        # Credenciales que se renuevan solas: un lote puede durar toda la noche y las de
        # AssumeRole vencen en 1 hora.
        from botocore.credentials import RefreshableCredentials
        from botocore.session import get_session

        sts = boto3.client("sts", region_name=cfg["s3"]["region"])

        def renovar():
            cred = sts.assume_role(RoleArn=cfg["s3"]["role_arn"],
                                   RoleSessionName=f"boveda-{cfg['cliente']}")["Credentials"]
            return {"access_key": cred["AccessKeyId"], "secret_key": cred["SecretAccessKey"],
                    "token": cred["SessionToken"], "expiry_time": cred["Expiration"].isoformat()}

        bs = get_session()
        bs._credentials = RefreshableCredentials.create_from_metadata(
            metadata=renovar(), refresh_using=renovar, method="sts-assume-role")
        return boto3.Session(botocore_session=bs).client("s3", config=bc)
    return boto3.client("s3", config=bc)


class ConsultaS3:
    """HEAD opcional: solo si el rol tiene s3:GetObject. Si da 403 se desactiva."""

    def __init__(self, s3, bucket, activo):
        self.s3, self.bucket, self.activo = s3, bucket, activo

    def sha256_remoto(self, key):
        if not self.activo:
            return None
        try:
            r = self.s3.head_object(Bucket=self.bucket, Key=key)
            return r.get("Metadata", {}).get("sha256"), r.get("VersionId")
        except BotoCoreError as e:
            LOG.warning("No se pudo consultar S3 (%s). Se omite la consulta remota.", e)
            self.activo = False
            return None
        except ClientError as e:
            code = e.response.get("Error", {}).get("Code", "")
            if code in ("404", "NoSuchKey", "NotFound"):
                return None
            if code in ("403", "AccessDenied", "Forbidden"):
                LOG.warning("El rol no puede leer metadatos en S3 (403). Se omite la consulta remota; "
                            "la idempotencia dependerá solo del estado local.")
                self.activo = False
                return None
            raise


def _args_objeto(cfg, key, sha256_hex, c):
    args = {
        "Bucket": cfg["s3"]["bucket"],
        "Key": key,
        "ContentType": c.get("mimetype") or ("application/json" if c["doc_tipo"] == "json" else "application/pdf"),
        # Object Lock exige verificación de integridad en cada PUT / parte; S3 valida el SHA-256.
        "ChecksumAlgorithm": "SHA256",
        "Metadata": {
            "sha256": sha256_hex,
            "cliente": cfg["cliente"],
            "odoo-move-id": str(c["move_id"]),
            "odoo-move-name": _meta(c.get("move_name")),
            "odoo-move-type": _meta(c.get("move_type")),
            "odoo-attachment-id": str(c["attachment_id"]),
            "odoo-attachment-name": _meta(c.get("nombre")),
            "odoo-attachment-created": _meta(c.get("create_date")),
            "fecha-documento": _meta(c.get("fecha_doc")),
            "boveda-sync": VERSION,
        },
    }
    if cfg["s3"]["storage_class"]:
        args["StorageClass"] = cfg["s3"]["storage_class"]
    return args


def subir(s3, cfg, key, data, sha256_hex, c):
    args = _args_objeto(cfg, key, sha256_hex, c)
    args["Body"] = data
    args["ChecksumSHA256"] = base64.b64encode(bytes.fromhex(sha256_hex)).decode()
    r = s3.put_object(**args)
    return r.get("VersionId")


def subir_multipart(s3, cfg, key, ruta, sha256_hex, c, parte_bytes):
    """Multipart desde el disco, parte por parte (no carga el archivo en memoria).

    Cada parte lleva su SHA-256 (S3 lo valida, y Object Lock lo exige). Además se vuelve a
    calcular el SHA-256 completo mientras se sube: si el archivo cambió desde que se calculó
    el hash, se aborta la carga y el documento queda como error para reintentarse.
    """
    args = _args_objeto(cfg, key, sha256_hex, c)
    bucket = args["Bucket"]
    mpu = s3.create_multipart_upload(**args)
    upload_id = mpu["UploadId"]
    try:
        partes, total = [], hashlib.sha256()
        with open(ruta, "rb") as f:
            for n, bloque in enumerate(iter(lambda: f.read(parte_bytes), b""), start=1):
                total.update(bloque)
                h = base64.b64encode(hashlib.sha256(bloque).digest()).decode()
                rp = s3.upload_part(Bucket=bucket, Key=key, UploadId=upload_id, PartNumber=n, Body=bloque,
                                    ChecksumAlgorithm="SHA256", ChecksumSHA256=h)
                partes.append({"PartNumber": n, "ETag": rp["ETag"], "ChecksumSHA256": h})
        if total.hexdigest() != sha256_hex:
            raise ErrorContenido("el archivo cambió mientras se subía; se reintentará")
        r = s3.complete_multipart_upload(Bucket=bucket, Key=key, UploadId=upload_id,
                                         MultipartUpload={"Parts": partes})
        return r.get("VersionId")
    except BaseException:
        try:
            s3.abort_multipart_upload(Bucket=bucket, Key=key, UploadId=upload_id)
        except Exception:  # sin permiso: la regla de ciclo de vida limpia cargas incompletas a los 7 días
            pass
        raise


# --------------------------------------------------------------------------- #
# Procesamiento
# --------------------------------------------------------------------------- #
CAMPOS_REPORTE = ["accion", "move_id", "move_name", "move_type", "doc_tipo", "fecha_doc", "attachment_id",
                  "nombre_odoo", "origen", "tamano", "sha256", "sha1_odoo_ok", "s3_key", "s3_version_id", "detalle"]


def _conexiones_por_hilo(cfg):
    """Cada hilo que necesite leer db_datas abre su propia conexión (psycopg2 no comparte bien)."""
    local, todas, candado = threading.local(), [], threading.Lock()

    def obtener():
        con = getattr(local, "con", None)
        if con is None:
            con = conectar_db(cfg)
            con.autocommit = True  # sin transacciones largas en la base de Odoo
            local.con = con
            with candado:
                todas.append(con)
        return con

    def cerrar():
        for con in todas:
            try:
                con.close()
            except Exception:
                pass

    return obtener, cerrar


def trabajar(ctx, c, previo, key):
    """Lo que corre en paralelo: leer, calcular hashes, consultar S3 y subir. No toca el SQLite."""
    res = {"fila": {}, "accion": None}
    fila = res["fila"]
    try:
        cont = leer_contenido(ctx.con_hilo, ctx.cfg, c, ctx.umbral)
        res.update(sha256=cont.sha256, tamano=cont.tamano, sha1_ok=cont.sha1_ok, origen=cont.origen)
        fila.update(origen=cont.origen, tamano=cont.tamano, sha256=cont.sha256, sha1_odoo_ok=cont.sha1_ok)
        if previo and previo["sha256"] == cont.sha256:
            # Mismo contenido (p. ej. el mismo archivo re-enviado como nuevo adjunto).
            res["accion"] = "omitido_sin_cambio"
            fila.update(s3_key=previo["s3_key"], s3_version_id=previo["s3_version_id"])
            return res
        fila["s3_key"] = key
        if not previo:
            rem = ctx.remoto.sha256_remoto(key)
            if rem and rem[0] == cont.sha256:
                res.update(accion="omitido_ya_en_s3", version=rem[1])
                fila["s3_version_id"] = rem[1]
                return res
        res["multipart"] = cont.data is None
        if res["multipart"]:
            fila["detalle"] = "multipart"
        if ctx.dry_run:
            res["accion"] = "subiria"
            return res
        if res["multipart"]:
            version = subir_multipart(ctx.s3, ctx.cfg, key, cont.ruta, cont.sha256, c, ctx.parte)
        else:
            version = subir(ctx.s3, ctx.cfg, key, cont.data, cont.sha256, c)
        res.update(accion="subido", version=version)
        fila["s3_version_id"] = version
        return res
    except (ErrorContenido, ClientError, BotoCoreError, OSError, psycopg2.Error) as e:
        res["accion"] = "error"
        fila["detalle"] = str(e)[:500]
        return res


def _porcentaje(hist):
    total, pend = hist.get("total_inicial"), hist.get("pendientes_documentos")
    if hist.get("estado") == "completo":
        return 100.0
    if not total or pend is None:
        return None
    return round(max(0.0, min(100.0, 100.0 * (total - pend) / total)), 2)


def publicar_progreso(cfg, estado, lotes, origen_prog, enviar=True, en_curso=None):
    """Escribe progreso.json (lo que la API consulta) y, si hay progreso_url, lo envía por POST."""
    hist = estado.get_json("historico") or {}
    if hist:
        hist["porcentaje"] = _porcentaje(hist)
    marca = estado.get_meta("marca_agua")
    if hist.get("estado") == "en_curso":
        fase = "historico_en_curso"
    elif marca:
        fase = "incremental"
    else:
        fase = "sin_iniciar"
    v = Ventana(lotes["ventana_inicio"], lotes["ventana_fin"], lotes["zona_horaria"])
    dentro, cierre, apertura = v.estado(ahora_utc())
    progreso = {
        "cliente": cfg["cliente"], "version": VERSION, "actualizado_en": ahora_utc().isoformat(),
        "fase": fase, "corriendo": en_curso is not None, "lote_en_curso": en_curso,
        "historico": hist or None, "marca_agua": marca, "errores_pendientes": estado.conteo_errores(),
        "ultimo_lote": estado.get_json("ultimo_lote"),
        "programacion": dict({k: lotes[k] for k in CLAVES_PROGRAMABLES}, origen=origen_prog),
        "ventana": {"definida": v.definida, "dentro_ahora": dentro,
                    "cierra": cierre.isoformat() if cierre else None,
                    "proxima_apertura": apertura.isoformat() if apertura else None},
    }
    try:
        escribir_json_atomico(cfg["progreso_json"], progreso)
    except OSError as e:
        LOG.warning("No se pudo escribir %s: %s", cfg["progreso_json"], e)
    url = cfg["programacion"]["progreso_url"]
    if enviar and url:
        try:
            _peticion_api(cfg, url, progreso)
        except Exception as e:
            LOG.warning("No se pudo enviar el progreso a la API (%s). Queda en %s", e, cfg["progreso_json"])
    return progreso


def procesar(cfg, args, run_id, lotes, origen_prog):
    estado = Estado(cfg["estado_db"])
    modo, dry = args.modo, args.dry_run
    campana = modo == "historico" and not args.limite  # histórico por lotes con cursor
    hist = estado.get_json("historico") or {}
    inicio = ahora_utc()
    ventana = Ventana(lotes["ventana_inicio"], lotes["ventana_fin"], lotes["zona_horaria"])
    aplica = lotes["ventana_aplica_a"] == "todos" or modo == "historico"
    if args.limite:
        # Una prueba con --limite es manual y acotada: no espera la ventana ni respeta la pausa.
        args.ignorar_ventana = True
    aplicar_ventana = aplica and ventana.definida and not args.ignorar_ventana
    topes = lotes if aplica else dict(lotes, max_docs=0, max_mb=0, max_minutos=0)
    limites = Limites(topes, ventana, aplicar_ventana, inicio)
    LOG.info("Programación (%s): ventana=%s%s, max_docs=%s, max_mb=%s, max_minutos=%s, hilos=%s",
             origen_prog, ventana.texto, "" if aplicar_ventana else " (no aplica a esta corrida)",
             topes["max_docs"] or "-", topes["max_mb"] or "-", topes["max_minutos"] or "-", lotes["hilos"])

    def sin_trabajo(motivo, mensaje):
        LOG.info(mensaje)
        if not dry:
            estado.set_json("ultimo_lote", {"run_id": run_id, "modo": modo, "inicio": inicio.isoformat(),
                                            "fin": ahora_utc().isoformat(), "detenido_por": motivo,
                                            "conteos": None})
            publicar_progreso(cfg, estado, lotes, origen_prog)
        return EXIT_OK, {"detenido_por": motivo}

    if campana and hist.get("estado") == "completo" and not args.reiniciar_historico:
        return sin_trabajo("historico_ya_completo",
                           f"El histórico ya está completo desde {hist.get('completado_en')}. "
                           "Use --modo auto/incremental, o --reiniciar-historico para recorrer todo de nuevo.")
    if aplica and lotes["pausado"] and not args.ignorar_ventana:
        return sin_trabajo("pausado", "La programación indica 'pausado': no se procesa nada en esta corrida.")
    if aplicar_ventana:
        dentro, _, apertura = ventana.estado(inicio)
        if not dentro:
            return sin_trabajo("fuera_de_ventana", f"Fuera de la ventana {ventana.texto}. Próxima apertura: "
                                                   f"{apertura.isoformat()}. Nada que hacer ahora.")
        LOG.info("Dentro de la ventana; este lote se detendrá a las %s (%s)",
                 limites.plazo.astimezone(ventana.tz).strftime("%Y-%m-%d %H:%M"), limites.motivo_plazo)

    con = conectar_db(cfg)
    inicio_db = ahora_db(con)
    cols_m, cols_a = columnas(con, "account_move"), columnas(con, "ir_attachment")
    con.rollback()

    desde, reintentar = None, None
    if modo == "incremental":
        if args.desde:
            desde = dt.datetime.fromisoformat(args.desde)
        else:
            marca = estado.get_meta("marca_agua")
            if not marca:
                LOG.error("No hay marca de agua: ejecute primero el modo 'historico' (o use --desde AAAA-MM-DD).")
                return EXIT_CONFIG, {}
            desde = dt.datetime.fromisoformat(marca) - dt.timedelta(hours=cfg["traslape_horas"])
        reintentar = estado.moves_con_error()
        LOG.info("Incremental desde %s (incluye traslape de %sh); %d asientos con error previo a reintentar",
                 desde, cfg["traslape_horas"], len(reintentar))

    consulta_recorrido = construir_consulta(cfg, cols_m, cols_a, desde, reintentar=reintentar)
    LOG.debug("Consulta:\n%s\nParámetros: %s", *consulta_recorrido)

    fases = []
    if campana:
        if args.reiniciar_historico or hist.get("estado") != "en_curso":
            hist = {"estado": "en_curso", "fase": "recorrido", "cursor": 0, "iniciado_en": inicio_db.isoformat(),
                    "lotes": 0, "documentos_procesados": 0, "subidos": 0, "bytes_subidos": 0,
                    "total_inicial": None, "bytes_estimados_inicial": None, "completado_en": None}
            LOG.info("Comienza una carga histórica nueva (cursor en 0).")
        if hist["fase"] == "recorrido":
            n, b = contar_pendientes(con, *consulta_recorrido, despues_de=hist["cursor"])
            if hist["total_inicial"] is None:
                hist["total_inicial"], hist["bytes_estimados_inicial"] = n, b
            hist.update(pendientes_documentos=n, pendientes_bytes_estimados=b)
            LOG.info("Histórico: %d documentos pendientes (~%.1f MB) a partir del asiento %s; lote n.º %d",
                     n, b / 1048576, hist["cursor"], hist["lotes"] + 1)
            fases.append(("recorrido", hist["cursor"]))
        fases.append(("reintentos", 0))
        if not dry:
            estado.set_json("historico", hist)
    else:
        fases.append((modo, 0))

    s3 = None if dry else cliente_s3(cfg, lotes["hilos"])
    if s3 is None and cfg["s3"]["consultar_s3_si_no_hay_estado"] and dry and not args.sin_aws:
        try:
            s3 = cliente_s3(cfg, lotes["hilos"])  # en dry-run solo para HEAD (lectura)
        except Exception as e:  # sin credenciales en la prueba local
            LOG.info("Dry-run sin cliente S3 (%s); no se consultarán objetos remotos.", e)
    remoto = ConsultaS3(s3, cfg["s3"]["bucket"], bool(s3) and cfg["s3"]["consultar_s3_si_no_hay_estado"])
    con_hilo, cerrar_hilos = _conexiones_por_hilo(cfg)
    ctx = types.SimpleNamespace(cfg=cfg, s3=s3, remoto=remoto, dry_run=dry, con_hilo=con_hilo,
                                umbral=lotes["multipart_umbral_mb"] * 1048576,
                                parte=lotes["multipart_parte_mb"] * 1048576)

    os.makedirs(cfg["reportes_dir"], exist_ok=True)
    sello = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    sufijo = "_dryrun" if dry else ""
    ruta_csv = os.path.join(cfg["reportes_dir"], f"{sello}_{modo}{sufijo}_{run_id[:8]}.csv")
    ruta_json = ruta_csv[:-4] + "_resumen.json"

    cont = {"candidatos": 0, "subidos": 0, "omitidos_sin_cambio": 0, "omitidos_ya_en_s3": 0,
            "errores": 0, "sha1_odoo_no_coincide": 0, "bytes_subidos": 0, "multipart": 0,
            "por_tipo": {"json": 0, "pdf": 0}}
    reservadas = {}
    hilos = lotes["hilos"]
    motivo = None

    with open(ruta_csv, "w", newline="", encoding="utf-8") as fcsv, \
            cf.ThreadPoolExecutor(max_workers=hilos, thread_name_prefix="subida") as pool:
        w = csv.DictWriter(fcsv, fieldnames=CAMPOS_REPORTE)
        w.writeheader()

        def aplicar(c, fila, res, previo, key):
            """En el hilo principal y en orden: estado local, CSV y contadores."""
            yo = (c["move_id"], c["doc_tipo"])
            fila.update(res["fila"])
            acc = fila["accion"] = res["accion"]
            if res.get("sha1_ok") is False:
                cont["sha1_odoo_no_coincide"] += 1
                LOG.warning("SHA-1 de Odoo no coincide (adjunto %s, %s). Se respalda igual.",
                            c["attachment_id"], c.get("nombre"))
            if acc == "omitido_sin_cambio":
                cont["omitidos_sin_cambio"] += 1
                if not dry:
                    estado.guardar(c, res["sha256"], res["tamano"], previo["s3_key"], previo["s3_version_id"])
                if reservadas.get(key) == yo and key != previo["s3_key"]:
                    del reservadas[key]
            elif acc == "omitido_ya_en_s3":
                cont["omitidos_ya_en_s3"] += 1
                if not dry:
                    estado.guardar(c, res["sha256"], res["tamano"], key, res.get("version"))
            elif acc in ("subido", "subiria"):
                cont["subidos"] += 1
                cont["bytes_subidos"] += res["tamano"]
                cont["multipart"] += 1 if res.get("multipart") else 0
                if acc == "subido":
                    estado.guardar(c, res["sha256"], res["tamano"], key, res.get("version"))
                    LOG.info("Subido %s (%d bytes, sha256=%s…)%s", key, res["tamano"], res["sha256"][:12],
                             " [multipart]" if res.get("multipart") else "")
                else:
                    LOG.debug("[dry-run] subiría %s (%d bytes)", key, res["tamano"])
            else:
                cont["errores"] += 1
                LOG.error("Error en move %s / %s (adjunto %s): %s", c["move_id"], c["doc_tipo"],
                          c["attachment_id"], fila.get("detalle"))
                if not dry:
                    estado.registrar_error(c["move_id"], c["doc_tipo"], fila.get("detalle"))
            if acc != "error" and not dry:
                estado.quitar_error(*yo)
            w.writerow(fila)

        def recorrer(gen, guardar_cursor):
            """Envía documentos al pool en orden de asiento. Devuelve (motivo de corte, último asiento)."""
            pend = collections.deque()
            mov_actual, motivo_corte = None, None
            t_guardado = time.monotonic()

            def cosechar(bloquear_uno):
                while pend and (bloquear_uno or pend[0][2].done()):
                    c_, fila_, fut, previo_, key_ = pend.popleft()
                    aplicar(c_, fila_, fut.result(), previo_, key_)
                    bloquear_uno = False

            try:
                for c in gen:
                    if c["move_id"] != mov_actual:
                        # Solo se corta entre asientos: el JSON y el PDF de un asiento van juntos.
                        motivo_corte = limites.agotado(cont["candidatos"], cont["bytes_subidos"])
                        if motivo_corte:
                            break
                        mov_actual = c["move_id"]
                    cont["candidatos"] += 1
                    cont["por_tipo"][c["doc_tipo"]] += 1
                    fila = {"move_id": c["move_id"], "move_name": c.get("move_name"),
                            "move_type": c.get("move_type"), "doc_tipo": c["doc_tipo"],
                            "fecha_doc": c.get("fecha_doc"), "attachment_id": c["attachment_id"],
                            "nombre_odoo": c.get("nombre")}
                    previo = estado.doc(c["move_id"], c["doc_tipo"])
                    # Atajo barato: mismo adjunto y mismo checksum de Odoo -> nada que leer ni subir.
                    if (previo and not args.revalidar and previo["attachment_id"] == c["attachment_id"]
                            and c.get("checksum") and previo["odoo_checksum"] == c.get("checksum")):
                        cont["omitidos_sin_cambio"] += 1
                        fila.update(accion="omitido_sin_cambio", sha256=previo["sha256"], s3_key=previo["s3_key"],
                                    s3_version_id=previo["s3_version_id"])
                        if not dry:
                            estado.quitar_error(c["move_id"], c["doc_tipo"])
                        w.writerow(fila)
                    else:
                        key = construir_llave(cfg, c, estado, reservadas)
                        pend.append((c, fila, pool.submit(trabajar, ctx, c, previo, key), previo, key))
                        while len(pend) >= hilos * 4:
                            cosechar(True)
                    cosechar(False)

                    if time.monotonic() - t_guardado >= 30:
                        t_guardado = time.monotonic()
                        if guardar_cursor:
                            # Todo asiento con id <= seguro ya terminó (los anteriores al primero pendiente
                            # y al que se está enviando).
                            seguro = min(pend[0][0]["move_id"] if pend else mov_actual, mov_actual) - 1
                            if seguro > hist["cursor"]:
                                hist["cursor"] = seguro
                                estado.set_json("historico", hist)
                        if not dry:
                            publicar_progreso(cfg, estado, lotes, origen_prog, enviar=False,
                                              en_curso=dict(cont, run_id=run_id, modo=modo, inicio=inicio.isoformat()))
                        LOG.info("Avance: %s", {k: v for k, v in cont.items() if k != "por_tipo"})
            finally:
                if hasattr(gen, "close"):
                    gen.close()
                while pend:
                    cosechar(True)
            return motivo_corte, mov_actual

        for fase, despues_de in fases:
            if fase == "reintentos":
                ids = estado.moves_con_error() if not dry else []
                if not ids:
                    continue
                hist["fase"] = "reintentos"
                LOG.info("Histórico: recorrido terminado; reintentando %d asientos que tuvieron error.", len(ids))
                sql, params = construir_consulta(cfg, cols_m, cols_a, solo_moves=ids)
            else:
                sql, params = consulta_recorrido
            gen = candidatos_paginados(con, sql, params, despues_de, lotes["tamano_pagina"], args.limite)
            motivo, ultimo = recorrer(gen, guardar_cursor=campana and fase == "recorrido" and not dry)
            if campana and fase == "recorrido" and not dry:
                if ultimo is not None:
                    hist["cursor"] = max(hist["cursor"], ultimo)
                if motivo is None:
                    hist["fase"] = "reintentos"
                estado.set_json("historico", hist)
            if motivo:
                break

    if campana:
        hist["lotes"] += 1
        hist["documentos_procesados"] += cont["candidatos"]
        hist["subidos"] += cont["subidos"]
        hist["bytes_subidos"] += cont["bytes_subidos"]
        if motivo is None:
            hist.update(estado="completo", fase="completo", completado_en=ahora_utc().isoformat(),
                        pendientes_documentos=0, pendientes_bytes_estimados=0)
        else:
            n, b = contar_pendientes(con, *consulta_recorrido, despues_de=hist["cursor"]) \
                if hist["fase"] == "recorrido" else (0, 0)
            hist.update(pendientes_documentos=n, pendientes_bytes_estimados=b)
        hist["pendientes_calculado_en"] = ahora_utc().isoformat()
    con.close()
    cerrar_hilos()

    resumen = {
        "run_id": run_id, "version": VERSION, "cliente": cfg["cliente"], "modo": modo,
        "dry_run": dry, "limite": args.limite, "detenido_por": motivo,
        "programacion": dict({k: lotes[k] for k in CLAVES_PROGRAMABLES}, origen=origen_prog),
        "desde": desde.isoformat() if desde else None, "inicio_db": inicio_db.isoformat(),
        "fin": ahora_utc().isoformat(), "conteos": cont,
        "historico": hist if campana else None,
        "reporte_csv": os.path.basename(ruta_csv),
        "sha256_reporte_csv": hashlib.sha256(open(ruta_csv, "rb").read()).hexdigest(),
    }
    with open(ruta_json, "w", encoding="utf-8") as f:
        json.dump(resumen, f, ensure_ascii=False, indent=2, default=str)

    if not dry:
        if campana:
            estado.set_json("historico", hist)
            if hist["estado"] == "completo":
                # El incremental arranca desde el inicio de la carga histórica (menos el traslape),
                # así revisa todo lo que cambió durante las noches que duró.
                estado.set_meta("marca_agua", hist["iniciado_en"])
                LOG.info("Histórico COMPLETO en %d lote(s). Desde ahora corre el incremental.", hist["lotes"])
        elif modo == "incremental" and not args.limite and motivo is None:
            # Los documentos con error quedan en errores_pendientes y se reintentan en cada corrida,
            # así que la marca puede avanzar aunque alguno haya fallado.
            estado.set_meta("marca_agua", inicio_db.isoformat())
        estado.set_json("ultimo_lote", {"run_id": run_id, "modo": modo, "inicio": inicio.isoformat(),
                                        "fin": resumen["fin"], "detenido_por": motivo, "conteos": cont,
                                        "reporte_csv": resumen["reporte_csv"]})
    estado.registrar_ejecucion(run_id, modo, dry, resumen["inicio_db"], resumen["fin"],
                               dict(cont, detenido_por=motivo))

    if not dry and cfg["s3"]["subir_bitacora"] and s3 is not None:
        base = "/".join(p for p in (cfg["s3"]["prefijo_raiz"], cfg["cliente"], "_bitacora", sello[:4]) if p)
        for ruta, ctype in ((ruta_csv, "text/csv"), (ruta_json, "application/json")):
            try:
                with open(ruta, "rb") as f:
                    data = f.read()
                h = hashlib.sha256(data).hexdigest()
                s3.put_object(Bucket=cfg["s3"]["bucket"], Key=f"{base}/{os.path.basename(ruta)}", Body=data,
                              ContentType=ctype, ChecksumAlgorithm="SHA256",
                              ChecksumSHA256=base64.b64encode(bytes.fromhex(h)).decode(),
                              Metadata={"sha256": h, "cliente": cfg["cliente"]})
            except (ClientError, BotoCoreError, OSError) as e:
                LOG.error("No se pudo subir la bitácora %s a S3: %s", ruta, e)

    if not dry:
        publicar_progreso(cfg, estado, lotes, origen_prog)
    LOG.info("Resumen: %s", json.dumps(cont, ensure_ascii=False))
    if motivo:
        LOG.info("Lote detenido por: %s. La próxima corrida continúa desde el asiento %s.", motivo,
                 hist.get("cursor") if campana else "-")
    LOG.info("Reporte: %s", ruta_csv)
    return (EXIT_OK if cont["errores"] == 0 else EXIT_CON_ERRORES), resumen


def verificar(cfg, args, run_id):
    """Conteos Odoo vs estado local; y si se puede, sha256 del estado vs metadatos en S3."""
    estado = Estado(cfg["estado_db"])
    con = conectar_db(cfg)
    sql, params = construir_consulta(cfg, columnas(con, "account_move"), columnas(con, "ir_attachment"))
    odoo = {(c["move_id"], c["doc_tipo"]): c["attachment_id"] for c in candidatos(con, sql, params)}
    con.close()
    local = {(d["move_id"], d["doc_tipo"]): d for d in estado.todos()}

    faltan = sorted(set(odoo) - set(local))
    desactualizados = sorted(k for k in set(odoo) & set(local) if odoo[k] != local[k]["attachment_id"])
    res = {"odoo_documentos": len(odoo), "estado_local": len(local), "faltan_en_boveda": len(faltan),
           "adjunto_mas_nuevo_no_respaldado": len(desactualizados),
           "s3_revisados": 0, "s3_hash_ok": 0, "s3_hash_distinto": [], "s3_no_encontrado": [],
           "s3_sin_permiso_lectura": False}

    if not args.sin_s3:
        s3 = cliente_s3(cfg)
        for d in local.values():
            try:
                kw = {"Bucket": cfg["s3"]["bucket"], "Key": d["s3_key"]}
                if d["s3_version_id"]:
                    kw["VersionId"] = d["s3_version_id"]
                h = s3.head_object(**kw)
                res["s3_revisados"] += 1
                if h.get("Metadata", {}).get("sha256") == d["sha256"]:
                    res["s3_hash_ok"] += 1
                else:
                    res["s3_hash_distinto"].append(d["s3_key"])
            except ClientError as e:
                code = e.response.get("Error", {}).get("Code", "")
                if code in ("403", "AccessDenied", "Forbidden"):
                    res["s3_sin_permiso_lectura"] = True
                    break
                res["s3_no_encontrado"].append(d["s3_key"])

    os.makedirs(cfg["reportes_dir"], exist_ok=True)
    sello = dt.datetime.now(dt.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    ruta = os.path.join(cfg["reportes_dir"], f"{sello}_verificacion_{run_id[:8]}.json")
    detalle = dict(res, ejemplos_faltantes=[list(k) for k in faltan[:200]],
                   ejemplos_desactualizados=[list(k) for k in desactualizados[:200]])
    with open(ruta, "w", encoding="utf-8") as f:
        json.dump(detalle, f, ensure_ascii=False, indent=2)
    LOG.info("Verificación: %s", json.dumps({k: (len(v) if isinstance(v, list) else v) for k, v in res.items()},
                                           ensure_ascii=False))
    LOG.info("Reporte: %s", ruta)
    ok = not faltan and not desactualizados and not res["s3_hash_distinto"] and not res["s3_no_encontrado"]
    return (EXIT_OK if ok else EXIT_CON_ERRORES), res


def diagnostico(cfg, args, run_id):
    """Muestra qué hay en Odoo sin leer archivos ni tocar S3. Ejecutar primero."""
    con = conectar_db(cfg)
    cols_m, cols_a = columnas(con, "account_move"), columnas(con, "ir_attachment")
    print(f"\nVersión del servidor PostgreSQL: {con.server_version}")
    print("account_move  -> invoice_date:", "invoice_date" in cols_m, "| move_type:", "move_type" in cols_m,
          "| type:", "type" in cols_m, "| state:", "state" in cols_m)
    print("ir_attachment -> checksum:", "checksum" in cols_a, "| res_field:", "res_field" in cols_a,
          "| db_datas:", "db_datas" in cols_a)
    with con.cursor() as cur:
        rf = "COALESCE(res_field, '')" if "res_field" in cols_a else "''"
        cur.execute(f"""
            SELECT COALESCE(mimetype, '?'), lower(substring(name from '\\.([A-Za-z0-9]+)$')) AS ext,
                   {rf} AS campo, (store_fname IS NOT NULL) AS en_filestore, count(*),
                   pg_size_pretty(sum(COALESCE(file_size, 0))::bigint)
              FROM ir_attachment WHERE res_model = 'account.move'
             GROUP BY 1, 2, 3, 4 ORDER BY 5 DESC LIMIT 40""")
        print("\nAdjuntos de account.move por mimetype / extensión / campo / ubicación:")
        print(f"{'mimetype':35} {'ext':6} {'res_field':20} {'filestore':9} {'cantidad':>9} {'tamaño':>10}")
        for r in cur.fetchall():
            print(f"{r[0][:35]:35} {str(r[1])[:6]:6} {r[2][:20]:20} {str(r[3]):9} {r[4]:9} {r[5]:>10}")
    sql, params = construir_consulta(cfg, cols_m, cols_a)
    with con.cursor() as cur:
        cur.execute(f"SELECT doc_tipo, count(*), min(fecha_doc), max(fecha_doc) FROM ({sql}) q GROUP BY 1", params)
        print("\nDocumentos que se respaldarían (último adjunto por asiento y tipo):")
        for r in cur.fetchall():
            print(f"  {r[0]}: {r[1]} documentos, fechas {r[2]} a {r[3]}")
        cur.execute(f"SELECT move_name, doc_tipo, nombre, fecha_doc FROM ({sql}) q ORDER BY fecha_doc DESC NULLS LAST "
                    f"LIMIT 10", params)
        print("\nEjemplos recientes:")
        for r in cur.fetchall():
            print(f"  {r[0]} | {r[1]} | {r[2]} | {r[3]}")
    con.close()
    return EXIT_OK, {}


# --------------------------------------------------------------------------- #
def main(argv=None):
    global _DESFASE_RELOJ
    p = argparse.ArgumentParser(description="Respaldo de documentos fiscales de Odoo a la bóveda S3")
    p.add_argument("--config", required=True, help="Ruta al archivo .ini del cliente")
    p.add_argument("--modo", required=True,
                   choices=["diagnostico", "historico", "incremental", "auto", "verificar", "estado"])
    p.add_argument("--dry-run", action="store_true", help="No sube nada ni modifica el estado local")
    p.add_argument("--limite", type=int, help="Prueba: procesar solo N documentos, sin usar el cursor del histórico")
    p.add_argument("--desde", help="Incremental: fecha/hora ISO desde la cual buscar cambios")
    p.add_argument("--revalidar", action="store_true",
                   help="Releer y recalcular el hash de todo, aunque el estado diga que no cambió")
    p.add_argument("--sin-s3", action="store_true", help="verificar: no consultar S3, solo Odoo vs estado local")
    p.add_argument("--sin-aws", action="store_true", help="dry-run: no crear cliente AWS en absoluto")
    g = p.add_argument_group("lotes (sobrescriben [lotes] y la programación de la API)")
    g.add_argument("--ventana", help="HH:MM-HH:MM en la zona horaria (ej. 22:00-05:00), o 'ninguna'")
    g.add_argument("--zona-horaria", dest="zona_horaria", help="Ej. America/El_Salvador")
    g.add_argument("--max-docs", dest="max_docs", type=int, help="Tope de documentos por corrida (0 = sin tope)")
    g.add_argument("--max-mb", dest="max_mb", type=float, help="Tope de MB subidos por corrida (0 = sin tope)")
    g.add_argument("--max-minutos", dest="max_minutos", type=int, help="Tope de minutos por corrida (0 = sin tope)")
    g.add_argument("--hilos", type=int, help="Subidas en paralelo (1-16)")
    g.add_argument("--ignorar-ventana", action="store_true",
                   help="Correr ahora aunque esté fuera de la ventana o en pausa (los topes sí aplican)")
    g.add_argument("--reiniciar-historico", action="store_true",
                   help="historico: empezar una carga completa nueva desde el primer asiento")
    p.add_argument("--ahora", help=argparse.SUPPRESS)  # pruebas: simula la hora actual (ISO con zona)
    p.add_argument("-v", "--verbose", action="store_true")
    args = p.parse_args(argv)

    cfg = cargar_config(args.config)
    run_id = str(uuid.uuid4())
    configurar_logs(cfg, run_id, args.verbose, sys.stderr if args.modo == "estado" else None)
    if args.ahora:
        simulada = dt.datetime.fromisoformat(args.ahora)
        if simulada.tzinfo is None:
            raise SystemExit("--ahora necesita zona horaria, ej. 2026-12-15T23:00:00-06:00")
        _DESFASE_RELOJ = simulada - dt.datetime.now(dt.timezone.utc)

    if args.modo == "diagnostico":
        return diagnostico(cfg, args, run_id)[0]
    if args.modo == "estado":
        lotes, origen = resolver_programacion(cfg, args, consultar_api=False)
        prog = publicar_progreso(cfg, Estado(cfg["estado_db"]), lotes, origen, enviar=False)
        print(json.dumps(prog, ensure_ascii=False, indent=2, default=str))
        return EXIT_OK

    os.makedirs(os.path.dirname(os.path.abspath(cfg["estado_db"])), exist_ok=True)
    lock = open(cfg["estado_db"] + ".lock", "w")
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        LOG.error("Ya hay otra ejecución en curso para este cliente. Saliendo.")
        return EXIT_BLOQUEADO

    def _parar(signum, _frame):
        LOG.warning("Señal %s recibida: se termina lo que está en curso, se guarda el avance y se sale.", signum)
        DETENER.set()
    signal.signal(signal.SIGTERM, _parar)
    signal.signal(signal.SIGINT, _parar)

    if args.modo == "auto":
        est = Estado(cfg["estado_db"])
        hist = est.get_json("historico") or {}
        args.modo = "historico" if hist.get("estado") == "en_curso" or not est.get_meta("marca_agua") \
            else "incremental"
        LOG.info("Modo auto -> %s", args.modo)

    LOG.info("Inicio boveda_sync %s | cliente=%s modo=%s dry_run=%s limite=%s", VERSION, cfg["cliente"],
             args.modo, args.dry_run, args.limite)
    if args.modo == "verificar":
        codigo, _ = verificar(cfg, args, run_id)
    else:
        lotes, origen = resolver_programacion(cfg, args)
        codigo, _ = procesar(cfg, args, run_id, lotes, origen)
    LOG.info("Fin con código %s", codigo)
    return codigo


if __name__ == "__main__":
    sys.exit(main())

