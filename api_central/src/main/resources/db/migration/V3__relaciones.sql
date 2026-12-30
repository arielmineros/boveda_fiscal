-- Relaciones entre documentos, sacadas del JSON de cada DTE y de su evento de invalidación:
--   documento_relacionado  notas de crédito o débito (y otros) que citan el documento que ajustan
--   retencion              el comprobante de retención (07) y los documentos a los que retiene
--   reemplazo              la factura invalidada y la que la reemplaza (codigoGeneracionR del evento)
-- El documento relacionado se busca al consultar, por (cliente, código): así no importa en qué orden se guardaron.

ALTER TABLE corrida DROP CONSTRAINT corrida_modo_check;
ALTER TABLE corrida ADD CONSTRAINT corrida_modo_check
    CHECK (modo IN ('inicial', 'incremental', 'rango', 'documento', 'verificar', 'relaciones'));

-- código de generación del evento de invalidación, para encontrar la factura también por ese código
ALTER TABLE documento ADD COLUMN codigo_invalidacion TEXT;
CREATE INDEX documento_codigo_invalidacion ON documento (cliente_id, codigo_invalidacion)
    WHERE codigo_invalidacion IS NOT NULL;

CREATE TABLE documento_relacion (
    id                BIGSERIAL PRIMARY KEY,
    cliente_id        BIGINT NOT NULL REFERENCES cliente (id),
    -- el documento cuyo JSON trae la relación
    documento_id      BIGINT NOT NULL REFERENCES documento (id),
    origen            TEXT NOT NULL CHECK (origen IN ('dte_json', 'invalidacion_json')),
    tipo              TEXT NOT NULL CHECK (tipo IN ('documento_relacionado', 'retencion', 'reemplazo')),
    -- del documento relacionado, tal como lo cita el JSON
    tipo_dte          TEXT,
    -- 1 = físico (numero_documento es su número impreso), 2 = electrónico (es su código de generación)
    tipo_generacion   SMALLINT,
    numero_documento  TEXT NOT NULL,
    fecha_emision     DATE,
    UNIQUE (documento_id, origen, tipo, numero_documento)
);
CREATE INDEX documento_relacion_numero ON documento_relacion (cliente_id, numero_documento);
