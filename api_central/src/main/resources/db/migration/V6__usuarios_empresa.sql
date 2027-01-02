-- El usuario con el que cada empresa consulta sus documentos en la web. La contraseña se guarda derivada (PBKDF2).
CREATE TABLE usuario_empresa (
    cliente_id  BIGINT PRIMARY KEY REFERENCES cliente (id),
    usuario     TEXT NOT NULL UNIQUE,
    clave_hash  TEXT NOT NULL
);
