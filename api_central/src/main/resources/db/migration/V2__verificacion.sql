-- Modo verificar: compara el almacén y Odoo contra el índice. No corrige nada; cada corrida deja su propio reporte.

ALTER TABLE corrida DROP CONSTRAINT corrida_modo_check;
ALTER TABLE corrida ADD CONSTRAINT corrida_modo_check
    CHECK (modo IN ('inicial', 'incremental', 'rango', 'documento', 'verificar'));

CREATE TABLE diferencia (
    id                 BIGSERIAL PRIMARY KEY,
    corrida_id         BIGINT NOT NULL REFERENCES corrida (id),
    tipo               TEXT NOT NULL,
    -- null si no se sabe de qué documento es (un archivo sin índice, un conteo que no cuadra)
    odoo_move_id       BIGINT,
    codigo_generacion  TEXT,
    rol                TEXT,
    ruta               TEXT,
    detalle            TEXT
);
CREATE INDEX diferencia_corrida ON diferencia (corrida_id, id);

-- para buscar en el índice los archivos que hay en el almacén
CREATE INDEX archivo_ruta ON archivo (ruta);
