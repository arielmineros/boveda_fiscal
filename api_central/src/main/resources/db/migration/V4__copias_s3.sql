-- Fase 3: qué versión de S3 corresponde a cada archivo. Va por bucket, porque el mismo índice pasa por el bucket de
-- prueba y después por el definitivo. archivo.ruta sigue siendo la ruta lógica, igual en disco y en S3.

ALTER TABLE corrida DROP CONSTRAINT corrida_modo_check;
ALTER TABLE corrida ADD CONSTRAINT corrida_modo_check
    CHECK (modo IN ('inicial', 'incremental', 'rango', 'documento', 'verificar', 'relaciones', 'copiar'));

CREATE TABLE copia_s3 (
    archivo_id  BIGINT NOT NULL REFERENCES archivo (id) ON DELETE CASCADE,
    bucket      TEXT NOT NULL,
    version_id  TEXT NOT NULL,
    copiado_en  TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (archivo_id, bucket)
);

-- nunca se usó: la reemplaza copia_s3
ALTER TABLE archivo DROP COLUMN s3_version_id;
