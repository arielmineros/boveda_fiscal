-- Empresas que se agregan y se configuran desde la web.
ALTER TABLE cliente_conexion ALTER COLUMN llave_ref DROP NOT NULL;
-- la llave de API escrita en la web, cifrada con la clave maestra (AES-256-GCM); si es null se usa llave_ref
ALTER TABLE cliente_conexion ADD COLUMN llave_cifrada BYTEA;
-- si la programación nocturna la sincroniza sola; apagado hasta que alguien lo active
ALTER TABLE cliente_conexion ADD COLUMN programada BOOLEAN NOT NULL DEFAULT FALSE;
-- 'web' = ya se editó en la web: el archivo de configuración deja de pisarla al arrancar
ALTER TABLE cliente_conexion ADD COLUMN origen TEXT NOT NULL DEFAULT 'config' CHECK (origen IN ('config', 'web'));
