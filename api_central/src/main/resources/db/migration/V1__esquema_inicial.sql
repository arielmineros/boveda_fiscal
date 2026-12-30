-- Índice de la Bóveda Fiscal. Los archivos nunca se modifican; el documento sí puede cambiar de estado.
-- Fechas y horas en UTC (timestamptz); la fecha de emisión es la fecha local de El Salvador del DTE.

CREATE TABLE cliente (
    id          BIGSERIAL PRIMARY KEY,
    -- primera carpeta de la ruta en el almacén: no se puede cambiar después
    codigo      TEXT NOT NULL UNIQUE CHECK (codigo ~ '^[a-z0-9][a-z0-9_-]{0,39}$'),
    nombre      TEXT NOT NULL,
    nit         TEXT,
    activo      BOOLEAN NOT NULL DEFAULT TRUE,
    creado_en   TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE cliente_conexion (
    cliente_id      BIGINT PRIMARY KEY REFERENCES cliente (id),
    url_base        TEXT NOT NULL,
    -- nombre del secreto que guarda la llave de API; la llave nunca se guarda aquí
    llave_ref       TEXT NOT NULL,
    version_odoo    TEXT,
    version_modulo  TEXT,
    ventana_inicio  TIME NOT NULL DEFAULT '22:00',
    ventana_fin     TIME NOT NULL DEFAULT '05:00',
    zona_horaria    TEXT NOT NULL DEFAULT 'America/El_Salvador',
    -- archivos por segundo como máximo
    ritmo_maximo    NUMERIC(6, 2) NOT NULL DEFAULT 3 CHECK (ritmo_maximo > 0),
    tamano_lote     INT NOT NULL DEFAULT 200 CHECK (tamano_lote BETWEEN 1 AND 200),
    actualizado_en  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE corrida (
    id              BIGSERIAL PRIMARY KEY,
    cliente_id      BIGINT NOT NULL REFERENCES cliente (id),
    modo            TEXT NOT NULL CHECK (modo IN ('inicial', 'incremental', 'rango', 'documento')),
    en_seco         BOOLEAN NOT NULL DEFAULT FALSE,
    parametros      JSONB NOT NULL DEFAULT '{}',
    iniciada_por    TEXT NOT NULL,
    inicio          TIMESTAMPTZ NOT NULL DEFAULT now(),
    fin             TIMESTAMPTZ,
    estado          TEXT NOT NULL CHECK (estado IN (
                        'EN_CURSO', 'TERMINADA', 'PAUSADA', 'DETENIDA', 'FALLIDA', 'INTERRUMPIDA')),
    -- por qué se detuvo: limite_de_archivos, fin_de_ventana, apagado
    motivo          TEXT,
    -- último documento (id de account.move) terminado en esta corrida
    cursor_move_id  BIGINT,
    contadores      JSONB NOT NULL DEFAULT '{}',
    error           TEXT
);
CREATE INDEX corrida_cliente ON corrida (cliente_id, inicio DESC);

CREATE TABLE checkpoint (
    cliente_id            BIGINT PRIMARY KEY REFERENCES cliente (id),
    -- inicial: la carga inicial no ha terminado; incremental: ya terminó
    fase                  TEXT NOT NULL CHECK (fase IN ('inicial', 'incremental')),
    ultimo_move_id        BIGINT NOT NULL DEFAULT 0,
    ultimo_attachment_id  BIGINT NOT NULL DEFAULT 0,
    -- hora de Odoo al empezar la última carga completa; el incremental revisa desde aquí menos el traslape
    marca_de_agua         TIMESTAMPTZ NOT NULL,
    actualizado_en        TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE documento (
    id                  BIGSERIAL PRIMARY KEY,
    cliente_id          BIGINT NOT NULL REFERENCES cliente (id),
    codigo_generacion   TEXT NOT NULL,
    numero_control      TEXT,
    tipo_dte            TEXT,
    odoo_move_id        BIGINT NOT NULL,
    odoo_move_name      TEXT,
    fecha_emision       DATE,
    receptor_documento  TEXT,
    receptor_nombre     TEXT,
    monto_total         NUMERIC(18, 2),
    moneda              TEXT,
    estado              TEXT NOT NULL CHECK (estado IN ('PROCESADO', 'INVALIDADO')),
    estado_cambiado_en  TIMESTAMPTZ,
    odoo_write_date     TIMESTAMPTZ,
    primera_vez_visto   TIMESTAMPTZ NOT NULL DEFAULT now(),
    actualizado_en      TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (cliente_id, codigo_generacion)
);
CREATE INDEX documento_fecha ON documento (cliente_id, fecha_emision);
CREATE INDEX documento_tipo_fecha ON documento (cliente_id, tipo_dte, fecha_emision);
CREATE INDEX documento_receptor ON documento (cliente_id, receptor_documento);
CREATE INDEX documento_control ON documento (cliente_id, numero_control);
CREATE INDEX documento_move ON documento (cliente_id, odoo_move_id);

CREATE TABLE archivo (
    id                  BIGSERIAL PRIMARY KEY,
    documento_id        BIGINT NOT NULL REFERENCES documento (id),
    rol                 TEXT NOT NULL CHECK (rol IN ('dte_json', 'dte_pdf', 'invalidacion_json', 'invalidacion_pdf')),
    version             INT NOT NULL CHECK (version > 0),
    sha256              CHAR(64) NOT NULL,
    tamano              BIGINT NOT NULL,
    -- dónde está hoy en el almacén: la vigente en la ruta del documento, las anteriores en _versiones/
    ruta                TEXT NOT NULL,
    s3_version_id       TEXT,
    odoo_attachment_id  BIGINT,
    odoo_sha1           CHAR(40),
    nombre_original     TEXT,
    origen_creado_en    TIMESTAMPTZ,
    guardado_en         TIMESTAMPTZ NOT NULL DEFAULT now(),
    vigente             BOOLEAN NOT NULL,
    corrida_id          BIGINT REFERENCES corrida (id),
    UNIQUE (documento_id, rol, sha256),
    UNIQUE (documento_id, rol, version)
);
CREATE UNIQUE INDEX archivo_vigente ON archivo (documento_id, rol) WHERE vigente;

CREATE TABLE documento_estado_hist (
    id               BIGSERIAL PRIMARY KEY,
    documento_id     BIGINT NOT NULL REFERENCES documento (id),
    estado_anterior  TEXT NOT NULL,
    estado_nuevo     TEXT NOT NULL,
    detectado_en     TIMESTAMPTZ NOT NULL DEFAULT now(),
    corrida_id       BIGINT REFERENCES corrida (id)
);
CREATE INDEX documento_estado_hist_documento ON documento_estado_hist (documento_id);

CREATE TABLE anomalia (
    id                 BIGSERIAL PRIMARY KEY,
    cliente_id         BIGINT NOT NULL REFERENCES cliente (id),
    documento_id       BIGINT REFERENCES documento (id),
    odoo_move_id       BIGINT NOT NULL,
    codigo_generacion  TEXT,
    -- '' si no es de un archivo en particular
    rol                TEXT NOT NULL DEFAULT '',
    tipo               TEXT NOT NULL,
    -- modulo: la reportó Odoo; api: la encontró la API al descargar o guardar
    origen             TEXT NOT NULL CHECK (origen IN ('modulo', 'api')),
    detalle            TEXT,
    odoo_attachment_id BIGINT,
    corrida_id         BIGINT REFERENCES corrida (id),
    primera_vez        TIMESTAMPTZ NOT NULL DEFAULT now(),
    ultima_vez         TIMESTAMPTZ NOT NULL DEFAULT now(),
    veces              INT NOT NULL DEFAULT 1,
    resuelta           BOOLEAN NOT NULL DEFAULT FALSE,
    resuelta_en        TIMESTAMPTZ
);
-- una sola abierta por documento, tipo y rol: repetir una corrida no las duplica
CREATE UNIQUE INDEX anomalia_abierta ON anomalia (cliente_id, odoo_move_id, tipo, rol) WHERE NOT resuelta;
CREATE INDEX anomalia_corrida ON anomalia (corrida_id);
