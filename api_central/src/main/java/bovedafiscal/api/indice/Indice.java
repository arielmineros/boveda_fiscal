package bovedafiscal.api.indice;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import bovedafiscal.api.config.BovedaProperties;

/** Todo el acceso a la base de la bóveda. Cada método es una sola sentencia; las transacciones las arma quien llama. */
@Repository
public class Indice {

    private final JdbcClient db;

    public Indice(JdbcClient db) {
        this.db = db;
    }

    // ------------------------------------------------------------------ clientes

    public record ClienteRegistrado(
            long id, String codigo, String nombre, boolean activo, String urlBase, String llaveRef,
            String ventanaInicio, String ventanaFin, String zonaHoraria, BigDecimal ritmoMaximo, int tamanoLote,
            String versionOdoo, String versionModulo, byte[] llaveCifrada, boolean programada) {
    }

    /** Lo que se puede cambiar de una empresa desde la web. */
    public record DatosCliente(String nombre, String url, java.time.LocalTime ventanaInicio,
                               java.time.LocalTime ventanaFin, boolean programada) {
    }

    private static final String CLIENTE = """
            SELECT c.id, c.codigo, c.nombre, c.activo, x.url_base, x.llave_ref,
                   to_char(x.ventana_inicio, 'HH24:MI') AS ventana_inicio, to_char(x.ventana_fin, 'HH24:MI') AS ventana_fin,
                   x.zona_horaria, x.ritmo_maximo, x.tamano_lote, x.version_odoo, x.version_modulo,
                   x.llave_cifrada, x.programada
              FROM cliente c JOIN cliente_conexion x ON x.cliente_id = c.id
            """;

    private static final RowMapper<ClienteRegistrado> CLIENTE_MAPPER = (rs, n) -> new ClienteRegistrado(
            rs.getLong("id"), rs.getString("codigo"), rs.getString("nombre"), rs.getBoolean("activo"),
            rs.getString("url_base"), rs.getString("llave_ref"), rs.getString("ventana_inicio"),
            rs.getString("ventana_fin"), rs.getString("zona_horaria"), rs.getBigDecimal("ritmo_maximo"),
            rs.getInt("tamano_lote"), rs.getString("version_odoo"), rs.getString("version_modulo"),
            rs.getBytes("llave_cifrada"), rs.getBoolean("programada"));

    public Optional<ClienteRegistrado> cliente(String codigo) {
        return db.sql(CLIENTE + " WHERE c.codigo = ?").param(codigo).query(CLIENTE_MAPPER).optional();
    }

    public List<ClienteRegistrado> clientes() {
        return db.sql(CLIENTE + " ORDER BY c.codigo").query(CLIENTE_MAPPER).list();
    }

    /** false si el código ya existe. */
    public boolean crearDesdeWeb(String codigo, DatosCliente d, byte[] llaveCifrada) {
        // una sola sentencia: o quedan las dos filas o ninguna
        return db.sql("""
                WITH nuevo AS (
                    INSERT INTO cliente (codigo, nombre) VALUES (:codigo, :nombre)
                    ON CONFLICT (codigo) DO NOTHING RETURNING id)
                INSERT INTO cliente_conexion (cliente_id, url_base, llave_cifrada, ventana_inicio, ventana_fin,
                                              programada, origen)
                SELECT id, :url, :llave, :inicio, :fin, :programada, 'web' FROM nuevo
                """).param("codigo", codigo).param("nombre", d.nombre()).param("url", d.url())
                .param("llave", llaveCifrada).param("inicio", d.ventanaInicio()).param("fin", d.ventanaFin())
                .param("programada", d.programada()).update() == 1;
    }

    /** {@code llaveCifrada} null = se conserva la que hay. */
    public void editarDesdeWeb(long id, DatosCliente d, byte[] llaveCifrada) {
        db.sql("""
                WITH c AS (UPDATE cliente SET nombre = :nombre WHERE id = :id)
                UPDATE cliente_conexion SET url_base = :url, ventana_inicio = :inicio, ventana_fin = :fin,
                    programada = :programada, llave_cifrada = COALESCE(CAST(:llave AS bytea), llave_cifrada),
                    origen = 'web', actualizado_en = now()
                 WHERE cliente_id = :id
                """).param("id", id).param("nombre", d.nombre()).param("url", d.url())
                .param("inicio", d.ventanaInicio()).param("fin", d.ventanaFin()).param("programada", d.programada())
                .param("llave", llaveCifrada, java.sql.Types.BINARY).update();
    }

    /**
     * Crea o actualiza el cliente y su conexión con lo que dice la configuración. Si ya se editó en la web, no lo toca.
     */
    public void registrar(BovedaProperties.Cliente c) {
        if (db.sql("SELECT count(*) FROM cliente c JOIN cliente_conexion x ON x.cliente_id = c.id "
                + "WHERE c.codigo = ? AND x.origen = 'web'").param(c.codigo()).query(Long.class).single() > 0) {
            return;
        }
        long id = db.sql("""
                INSERT INTO cliente (codigo, nombre, nit, activo) VALUES (:codigo, :nombre, :nit, :activo)
                ON CONFLICT (codigo) DO UPDATE SET nombre = EXCLUDED.nombre, nit = EXCLUDED.nit, activo = EXCLUDED.activo
                RETURNING id
                """).param("codigo", c.codigo()).param("nombre", c.nombre() == null ? c.codigo() : c.nombre())
                .param("nit", c.nit()).param("activo", c.activo()).query(Long.class).single();
        db.sql("""
                INSERT INTO cliente_conexion (cliente_id, url_base, llave_ref, ventana_inicio, ventana_fin, zona_horaria,
                                              ritmo_maximo, tamano_lote, programada)
                VALUES (:id, :url, :llave, CAST(:inicio AS time), CAST(:fin AS time), :zona, :ritmo, :lote, :programada)
                ON CONFLICT (cliente_id) DO UPDATE SET url_base = EXCLUDED.url_base, llave_ref = EXCLUDED.llave_ref,
                    ventana_inicio = EXCLUDED.ventana_inicio, ventana_fin = EXCLUDED.ventana_fin,
                    zona_horaria = EXCLUDED.zona_horaria, ritmo_maximo = EXCLUDED.ritmo_maximo,
                    tamano_lote = EXCLUDED.tamano_lote, programada = EXCLUDED.programada, actualizado_en = now()
                """).param("id", id).param("url", c.url()).param("llave", c.llaveRef())
                .param("inicio", c.ventanaInicio()).param("fin", c.ventanaFin()).param("zona", c.zonaHoraria())
                .param("ritmo", c.ritmo()).param("lote", c.lote()).param("programada", c.programada()).update();
    }

    public void anotarVersiones(long clienteId, String odoo, String modulo) {
        db.sql("UPDATE cliente_conexion SET version_odoo = ?, version_modulo = ? WHERE cliente_id = ?")
                .params(odoo, modulo, clienteId).update();
    }

    // ------------------------------------------------------------------ checkpoint

    public record Checkpoint(String fase, long ultimoMoveId, long ultimoAttachmentId, Instant marcaDeAgua) {
        public boolean inicialTerminada() {
            return "incremental".equals(fase);
        }
    }

    public Optional<Checkpoint> checkpoint(long clienteId) {
        return db.sql("SELECT * FROM checkpoint WHERE cliente_id = ?").param(clienteId)
                .query((rs, n) -> new Checkpoint(rs.getString("fase"), rs.getLong("ultimo_move_id"),
                        rs.getLong("ultimo_attachment_id"), instante(rs, "marca_de_agua")))
                .optional();
    }

    public void guardarCheckpoint(long clienteId, Checkpoint cp) {
        db.sql("""
                INSERT INTO checkpoint (cliente_id, fase, ultimo_move_id, ultimo_attachment_id, marca_de_agua)
                VALUES (:cliente, :fase, :move, :adjunto, :marca)
                ON CONFLICT (cliente_id) DO UPDATE SET fase = EXCLUDED.fase, ultimo_move_id = EXCLUDED.ultimo_move_id,
                    ultimo_attachment_id = EXCLUDED.ultimo_attachment_id, marca_de_agua = EXCLUDED.marca_de_agua,
                    actualizado_en = now()
                """).param("cliente", clienteId).param("fase", cp.fase()).param("move", cp.ultimoMoveId())
                .param("adjunto", cp.ultimoAttachmentId()).param("marca", ts(cp.marcaDeAgua())).update();
    }

    // ------------------------------------------------------------------ corridas

    public record Corrida(
            long id, long clienteId, String cliente, String modo, boolean enSeco, String parametros,
            String iniciadaPor, Instant inicio, Instant fin, String estado, String motivo, Long cursorMoveId,
            String contadores, String error) {
    }

    private static final String CORRIDA = """
            SELECT r.*, r.parametros::text AS parametros_json, r.contadores::text AS contadores_json, c.codigo
              FROM corrida r JOIN cliente c ON c.id = r.cliente_id
            """;

    private static final RowMapper<Corrida> CORRIDA_MAPPER = (rs, n) -> new Corrida(
            rs.getLong("id"), rs.getLong("cliente_id"), rs.getString("codigo"), rs.getString("modo"),
            rs.getBoolean("en_seco"), rs.getString("parametros_json"), rs.getString("iniciada_por"),
            instante(rs, "inicio"), instante(rs, "fin"), rs.getString("estado"), rs.getString("motivo"),
            rs.getObject("cursor_move_id", Long.class), rs.getString("contadores_json"), rs.getString("error"));

    public long crearCorrida(long clienteId, String modo, boolean enSeco, String parametrosJson, String iniciadaPor) {
        return db.sql("""
                INSERT INTO corrida (cliente_id, modo, en_seco, parametros, iniciada_por, estado)
                VALUES (?, ?, ?, CAST(? AS jsonb), ?, 'EN_CURSO') RETURNING id
                """).params(clienteId, modo, enSeco, parametrosJson, iniciadaPor).query(Long.class).single();
    }

    public Optional<Corrida> corrida(long id) {
        return db.sql(CORRIDA + " WHERE r.id = ?").param(id).query(CORRIDA_MAPPER).optional();
    }

    public List<Corrida> corridas(long clienteId, int limite) {
        return db.sql(CORRIDA + " WHERE r.cliente_id = ? ORDER BY r.id DESC LIMIT ?").params(clienteId, limite)
                .query(CORRIDA_MAPPER).list();
    }

    /** Avance de una corrida en curso. */
    public void anotarAvance(long id, Long cursor, String contadoresJson, String parametrosJson) {
        db.sql("""
                UPDATE corrida SET cursor_move_id = ?, contadores = CAST(? AS jsonb), parametros = CAST(? AS jsonb)
                 WHERE id = ?
                """).params(cursor, contadoresJson, parametrosJson, id).update();
    }

    public void cerrarCorrida(long id, String estado, String motivo, String error) {
        db.sql("UPDATE corrida SET estado = ?, motivo = ?, error = ?, fin = now() WHERE id = ?")
                .params(estado, motivo, error, id).update();
    }

    /** Vuelve a poner en curso una corrida detenida, para reanudarla. */
    public boolean reabrirCorrida(long id) {
        return db.sql("""
                UPDATE corrida SET estado = 'EN_CURSO', motivo = NULL, error = NULL, fin = NULL
                 WHERE id = ? AND estado IN ('PAUSADA', 'DETENIDA', 'FALLIDA', 'INTERRUMPIDA')
                """).param(id).update() == 1;
    }

    /** Las que quedaron EN_CURSO de un proceso que ya no existe. Se llama con el candado del cliente tomado. */
    public int interrumpirHuerfanas(long clienteId) {
        return db.sql("""
                UPDATE corrida SET estado = 'INTERRUMPIDA', motivo = 'proceso_terminado', fin = now()
                 WHERE cliente_id = ? AND estado = 'EN_CURSO'
                """).param(clienteId).update();
    }

    /** @param modo null = cualquiera */
    public boolean huboCorrida(long clienteId, String modo, String estado, String iniciadaPor, Instant desde) {
        return db.sql("""
                SELECT count(*) FROM corrida
                 WHERE cliente_id = :cliente AND (CAST(:modo AS text) IS NULL OR modo = :modo) AND estado = :estado
                   AND iniciada_por = :por AND inicio >= :desde
                """).param("cliente", clienteId).param("modo", modo).param("estado", estado)
                .param("por", iniciadaPor).param("desde", ts(desde)).query(Long.class).single() > 0;
    }

    // ------------------------------------------------------------------ documentos

    public record DocumentoIndice(long id, long odooMoveId, String estado) {
    }

    public Optional<DocumentoIndice> documento(long clienteId, String codigoGeneracion) {
        return db.sql("SELECT id, odoo_move_id, estado FROM documento WHERE cliente_id = ? AND codigo_generacion = ?")
                .params(clienteId, codigoGeneracion)
                .query((rs, n) -> new DocumentoIndice(rs.getLong(1), rs.getLong(2), rs.getString(3))).optional();
    }

    public record DatosDocumento(
            String codigoGeneracion, String numeroControl, String tipoDte, long odooMoveId, String odooMoveName,
            LocalDate fechaEmision, String receptorDocumento, String receptorNombre, BigDecimal montoTotal,
            String moneda, Instant odooWriteDate) {
    }

    public long insertarDocumento(long clienteId, DatosDocumento d, String estado) {
        return db.sql("""
                INSERT INTO documento (cliente_id, codigo_generacion, numero_control, tipo_dte, odoo_move_id,
                    odoo_move_name, fecha_emision, receptor_documento, receptor_nombre, monto_total, moneda, estado,
                    odoo_write_date)
                VALUES (:cliente, :codigo, :control, :tipo, :move, :nombre, :fecha, :receptor, :receptorNombre, :monto,
                        :moneda, :estado, :writeDate)
                RETURNING id
                """).params(datos(d)).param("cliente", clienteId).param("estado", estado)
                .query(Long.class).single();
    }

    /** Pone al día los datos de búsqueda. El estado se cambia aparte, con {@link #cambiarEstado}. */
    public void actualizarDocumento(long id, DatosDocumento d) {
        db.sql("""
                UPDATE documento SET numero_control = :control, tipo_dte = :tipo, odoo_move_name = :nombre,
                       fecha_emision = :fecha, receptor_documento = :receptor, receptor_nombre = :receptorNombre,
                       monto_total = :monto, moneda = :moneda, odoo_write_date = :writeDate, actualizado_en = now()
                 WHERE id = :id
                """).params(datos(d)).param("id", id).update();
    }

    private static Map<String, Object> datos(DatosDocumento d) {
        var m = new java.util.HashMap<String, Object>();
        m.put("codigo", d.codigoGeneracion());
        m.put("control", d.numeroControl());
        m.put("tipo", d.tipoDte());
        m.put("move", d.odooMoveId());
        m.put("nombre", d.odooMoveName());
        m.put("fecha", d.fechaEmision());
        m.put("receptor", d.receptorDocumento());
        m.put("receptorNombre", d.receptorNombre());
        m.put("monto", d.montoTotal());
        m.put("moneda", d.moneda());
        m.put("writeDate", ts(d.odooWriteDate()));
        return m;
    }

    public void cambiarEstado(long documentoId, String anterior, String nuevo, long corridaId) {
        db.sql("UPDATE documento SET estado = ?, estado_cambiado_en = now() WHERE id = ?")
                .params(nuevo, documentoId).update();
        db.sql("""
                INSERT INTO documento_estado_hist (documento_id, estado_anterior, estado_nuevo, corrida_id)
                VALUES (?, ?, ?, ?)
                """).params(documentoId, anterior, nuevo, corridaId).update();
    }

    // ------------------------------------------------------------------ archivos

    public record ArchivoIndice(
            long id, String rol, int version, String sha256, String odooSha1, Long odooAttachmentId, String ruta,
            boolean vigente, long tamano) {
    }

    private static final RowMapper<ArchivoIndice> ARCHIVO_MAPPER = (rs, n) -> new ArchivoIndice(
            rs.getLong("id"), rs.getString("rol"), rs.getInt("version"), rs.getString("sha256"),
            rs.getString("odoo_sha1"), rs.getObject("odoo_attachment_id", Long.class), rs.getString("ruta"),
            rs.getBoolean("vigente"), rs.getLong("tamano"));

    public List<ArchivoIndice> archivos(long documentoId, String rol) {
        return db.sql("SELECT * FROM archivo WHERE documento_id = ? AND rol = ? ORDER BY version")
                .params(documentoId, rol).query(ARCHIVO_MAPPER).list();
    }

    public List<ArchivoIndice> archivos(long documentoId) {
        return db.sql("SELECT * FROM archivo WHERE documento_id = ? ORDER BY rol, version")
                .param(documentoId).query(ARCHIVO_MAPPER).list();
    }

    // ------------------------------------------------------------------ usuarios de empresa

    public record UsuarioEmpresa(long clienteId, String claveHash) {
    }

    /** Solo de empresas activas. */
    public Optional<UsuarioEmpresa> usuarioEmpresa(String usuario) {
        return db.sql("""
                SELECT u.cliente_id, u.clave_hash FROM usuario_empresa u JOIN cliente c ON c.id = u.cliente_id
                 WHERE u.usuario = ? AND c.activo
                """).param(usuario).query((rs, n) -> new UsuarioEmpresa(rs.getLong(1), rs.getString(2))).optional();
    }

    public Optional<String> usuarioDe(long clienteId) {
        return db.sql("SELECT usuario FROM usuario_empresa WHERE cliente_id = ?").param(clienteId)
                .query(String.class).optional();
    }

    public String nombreCliente(long clienteId) {
        return db.sql("SELECT nombre FROM cliente WHERE id = ?").param(clienteId).query(String.class).single();
    }

    /** false si otra empresa ya usa ese nombre. */
    public boolean guardarUsuario(long clienteId, String usuario, String claveHash) {
        try {
            db.sql("""
                    INSERT INTO usuario_empresa (cliente_id, usuario, clave_hash) VALUES (?, ?, ?)
                    ON CONFLICT (cliente_id) DO UPDATE SET usuario = EXCLUDED.usuario, clave_hash = EXCLUDED.clave_hash
                    """).params(clienteId, usuario, claveHash).update();
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    public void quitarUsuario(long clienteId) {
        db.sql("DELETE FROM usuario_empresa WHERE cliente_id = ?").param(clienteId).update();
    }

    /** @param versionId la de S3 en ese bucket; null en disco o si todavía no se copió */
    public record ArchivoParaLeer(String rol, String ruta, long tamano, String versionId) {
    }

    /** Solo si el archivo es de ese cliente. */
    public Optional<ArchivoParaLeer> archivoParaLeer(long clienteId, long archivoId, String bucket) {
        return db.sql("""
                SELECT a.rol, a.ruta, a.tamano, c.version_id
                  FROM archivo a JOIN documento d ON d.id = a.documento_id
                  LEFT JOIN copia_s3 c ON c.archivo_id = a.id AND c.bucket = ?::text
                 WHERE d.cliente_id = ? AND a.id = ?
                """).params(bucket, clienteId, archivoId)
                .query((rs, n) -> new ArchivoParaLeer(rs.getString(1), rs.getString(2), rs.getLong(3),
                        rs.getString(4))).optional();
    }

    /** Un reenvío idéntico: mismo contenido, otro adjunto en Odoo. */
    public void anotarOrigen(long archivoId, Long attachmentId, String sha1) {
        db.sql("UPDATE archivo SET odoo_attachment_id = ?, odoo_sha1 = ? WHERE id = ?")
                .params(attachmentId, sha1, archivoId).update();
    }

    public void retirarVigente(long archivoId, String rutaDeVersion) {
        db.sql("UPDATE archivo SET vigente = FALSE, ruta = ? WHERE id = ?").params(rutaDeVersion, archivoId).update();
    }

    /** El contenido ya se había guardado antes como otra versión y vuelve a ser el vigente. */
    public void restituirVigente(long archivoId, String ruta, Long attachmentId, String sha1) {
        db.sql("UPDATE archivo SET vigente = TRUE, ruta = ?, odoo_attachment_id = ?, odoo_sha1 = ? WHERE id = ?")
                .params(ruta, attachmentId, sha1, archivoId).update();
    }

    public record NuevoArchivo(
            long documentoId, String rol, int version, String sha256, long tamano, String ruta,
            Long odooAttachmentId, String odooSha1, String nombreOriginal, Instant origenCreadoEn, long corridaId) {
    }

    /** Devuelve su id. */
    public long insertarArchivo(NuevoArchivo a) {
        return db.sql("""
                INSERT INTO archivo (documento_id, rol, version, sha256, tamano, ruta, odoo_attachment_id,
                                     odoo_sha1, nombre_original, origen_creado_en, vigente, corrida_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, TRUE, ?)
                RETURNING id
                """).params(a.documentoId(), a.rol(), a.version(), a.sha256(), a.tamano(), a.ruta(),
                        a.odooAttachmentId(), a.odooSha1(), a.nombreOriginal(), ts(a.origenCreadoEn()), a.corridaId())
                .query(Long.class).single();
    }

    // ------------------------------------------------------------------ copias en S3

    /** @param versionId la de la copia en ese bucket; reemplaza a la que hubiera */
    public void anotarCopia(long archivoId, String bucket, String versionId) {
        db.sql("""
                INSERT INTO copia_s3 (archivo_id, bucket, version_id) VALUES (?, ?, ?)
                ON CONFLICT (archivo_id, bucket) DO UPDATE SET version_id = EXCLUDED.version_id, copiado_en = now()
                """).params(archivoId, bucket, versionId).update();
    }

    public boolean tieneCopia(long archivoId, String bucket) {
        return db.sql("SELECT EXISTS (SELECT 1 FROM copia_s3 WHERE archivo_id = ? AND bucket = ?)")
                .params(archivoId, bucket).query(Boolean.class).single();
    }

    /** Hace que el modo copiar vuelva a subir la versión vigente. */
    public void olvidarCopiaVigente(long documentoId, String rol, String bucket) {
        db.sql("""
                DELETE FROM copia_s3 c USING archivo a
                 WHERE a.id = c.archivo_id AND a.documento_id = ? AND a.rol = ? AND a.vigente AND c.bucket = ?
                """).params(documentoId, rol, bucket).update();
    }

    public record ArchivoPorCopiar(
            long id, long documentoId, String rol, String sha256, long tamano, String ruta, boolean vigente,
            long odooMoveId, String codigoGeneracion) {
    }

    /** Los que no tienen copia en ese bucket, por id; las versiones anteriores de un archivo salen en orden. */
    public List<ArchivoPorCopiar> archivosPorCopiar(long clienteId, String bucket, boolean vigentes, long despuesDeId,
                                                    int limite) {
        return db.sql("""
                SELECT a.id, a.documento_id, a.rol, a.sha256, a.tamano, a.ruta, a.vigente, d.odoo_move_id,
                       d.codigo_generacion
                  FROM archivo a JOIN documento d ON d.id = a.documento_id
                 WHERE d.cliente_id = ? AND a.vigente = ? AND a.id > ?
                   AND NOT EXISTS (SELECT 1 FROM copia_s3 c WHERE c.archivo_id = a.id AND c.bucket = ?)
                 ORDER BY a.id LIMIT ?
                """).params(clienteId, vigentes, despuesDeId, bucket, limite)
                .query((rs, n) -> new ArchivoPorCopiar(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        rs.getLong(5), rs.getString(6), rs.getBoolean(7), rs.getLong(8), rs.getString(9))).list();
    }

    // ------------------------------------------------------------------ anomalías

    public record NuevaAnomalia(
            long clienteId, Long documentoId, long odooMoveId, String codigoGeneracion, String rol, String tipo,
            String origen, String detalle, Long attachmentId, long corridaId) {
    }

    /** Si ya está abierta la misma (documento, tipo y rol), solo suma una vez más. */
    public void anotarAnomalia(NuevaAnomalia a) {
        db.sql("""
                INSERT INTO anomalia (cliente_id, documento_id, odoo_move_id, codigo_generacion, rol, tipo, origen,
                                      detalle, odoo_attachment_id, corrida_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (cliente_id, odoo_move_id, tipo, rol) WHERE NOT resuelta DO UPDATE
                   SET veces = anomalia.veces + 1, ultima_vez = now(), detalle = EXCLUDED.detalle,
                       documento_id = COALESCE(EXCLUDED.documento_id, anomalia.documento_id),
                       odoo_attachment_id = EXCLUDED.odoo_attachment_id, corrida_id = EXCLUDED.corrida_id
                """).params(a.clienteId(), a.documentoId(), a.odooMoveId(), a.codigoGeneracion(),
                        a.rol() == null ? "" : a.rol(), a.tipo(), a.origen(), a.detalle(), a.attachmentId(),
                        a.corridaId())
                .update();
    }

    /**
     * Cierra las anomalías que el módulo ya no reporta para ese documento.
     *
     * @param vigentes "tipo|rol" de las que sí reportó
     */
    public void resolverAnomaliasDelModulo(long clienteId, long odooMoveId, Collection<String> vigentes) {
        db.sql("""
                UPDATE anomalia SET resuelta = TRUE, resuelta_en = now()
                 WHERE cliente_id = ? AND odoo_move_id = ? AND origen = 'modulo' AND NOT resuelta
                   AND NOT (tipo || '|' || rol = ANY(?))
                """).params(clienteId, odooMoveId, vigentes.toArray(String[]::new)).update();
    }

    /** Cierra las anomalías de descarga de un archivo que por fin se guardó bien. */
    public void resolverAnomaliasDeArchivo(long clienteId, long odooMoveId, String rol) {
        db.sql("""
                UPDATE anomalia SET resuelta = TRUE, resuelta_en = now()
                 WHERE cliente_id = ? AND odoo_move_id = ? AND rol = ? AND origen = 'api' AND NOT resuelta
                """).params(clienteId, odooMoveId, rol).update();
    }

    public List<Map<String, Object>> anomaliasDeCorrida(long corridaId, int limite) {
        return db.sql("""
                SELECT id, odoo_move_id, codigo_generacion, NULLIF(rol, '') AS rol, tipo, origen, detalle,
                       odoo_attachment_id, veces, resuelta
                  FROM anomalia WHERE corrida_id = ? ORDER BY id LIMIT ?
                """).params(corridaId, limite).query().listOfRows();
    }

    public Map<String, Object> resumen(long clienteId) {
        return db.sql("""
                SELECT (SELECT count(*) FROM documento WHERE cliente_id = :c) AS documentos,
                       (SELECT count(*) FROM documento WHERE cliente_id = :c AND estado = 'INVALIDADO') AS invalidados,
                       (SELECT count(*) FROM archivo a JOIN documento d ON d.id = a.documento_id
                         WHERE d.cliente_id = :c AND a.vigente) AS archivos_vigentes,
                       (SELECT count(*) FROM archivo a JOIN documento d ON d.id = a.documento_id
                         WHERE d.cliente_id = :c AND NOT a.vigente) AS versiones_anteriores,
                       (SELECT coalesce(sum(a.tamano), 0) FROM archivo a JOIN documento d ON d.id = a.documento_id
                         WHERE d.cliente_id = :c) AS bytes,
                       (SELECT count(*) FROM anomalia WHERE cliente_id = :c AND NOT resuelta) AS anomalias_abiertas
                """).param("c", clienteId).query().singleRow();
    }

    /** Búsqueda por código de generación o número de control, para restaurar un documento. */
    public List<Map<String, Object>> buscarDocumentos(long clienteId, String codigo, String control, LocalDate desde,
                                                      LocalDate hasta, int limite, long saltar) {
        return db.sql("""
                SELECT id, codigo_generacion, numero_control, tipo_dte, odoo_move_id, odoo_move_name,
                       to_char(fecha_emision, 'YYYY-MM-DD') AS fecha_emision, receptor_documento, receptor_nombre,
                       monto_total, moneda, estado, codigo_invalidacion, to_char(estado_cambiado_en AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS estado_cambiado_en
                  FROM documento
                 WHERE cliente_id = :c AND (CAST(:codigo AS text) IS NULL OR upper(codigo_generacion) = upper(:codigo)
                                            OR codigo_invalidacion = upper(:codigo))
                   -- basta un pedazo del número, con o sin guiones
                   AND (CAST(:control AS text) IS NULL
                        OR strpos(replace(upper(numero_control), '-', ''), replace(upper(:control), '-', '')) > 0)
                   AND (CAST(:desde AS date) IS NULL OR fecha_emision >= CAST(:desde AS date))
                   AND (CAST(:hasta AS date) IS NULL OR fecha_emision <= CAST(:hasta AS date))
                 ORDER BY id DESC LIMIT :limite OFFSET :saltar
                """).param("c", clienteId).param("codigo", codigo).param("control", control)
                .param("desde", desde == null ? null : desde.toString())
                .param("hasta", hasta == null ? null : hasta.toString())
                .param("limite", limite).param("saltar", saltar)
                .query().listOfRows();
    }

    // ------------------------------------------------------------------ relaciones

    /** Deja como relaciones del documento que vienen de {@code origen} (dte_json o invalidacion_json) las extraídas. */
    public void reemplazarRelaciones(long clienteId, long documentoId, String origen, Relaciones.Extraidas extraidas) {
        db.sql("DELETE FROM documento_relacion WHERE documento_id = ? AND origen = ?").params(documentoId, origen)
                .update();
        for (Relaciones.Relacion r : extraidas.relaciones()) {
            db.sql("""
                    INSERT INTO documento_relacion (cliente_id, documento_id, origen, tipo, tipo_dte, tipo_generacion,
                                                    numero_documento, fecha_emision)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """).params(clienteId, documentoId, origen, r.tipo(), r.tipoDte(), r.tipoGeneracion(),
                            r.numeroDocumento(), r.fechaEmision()).update();
        }
        if ("invalidacion_json".equals(origen)) {
            db.sql("UPDATE documento SET codigo_invalidacion = ? WHERE id = ?")
                    .params(extraidas.codigoEvento(), documentoId).update();
        }
    }

    private static final String VISTA_RELACIONADO = """
            d.id AS documento_id, d.numero_control, d.tipo_dte AS tipo_dte_en_boveda, d.estado,
            to_char(d.fecha_emision, 'YYYY-MM-DD') AS fecha_emision_en_boveda, d.monto_total
            """;

    /** Los documentos que cita el JSON de este; {@code documento_id} es null si el citado no está en la bóveda. */
    public List<Map<String, Object>> relacionesDe(long documentoId) {
        return db.sql("""
                SELECT r.tipo, r.origen, r.tipo_dte, r.tipo_generacion, r.numero_documento,
                       to_char(r.fecha_emision, 'YYYY-MM-DD') AS fecha_emision, """ + VISTA_RELACIONADO + """
                  FROM documento_relacion r
                  LEFT JOIN documento d ON d.cliente_id = r.cliente_id AND d.codigo_generacion = r.numero_documento
                 WHERE r.documento_id = ? ORDER BY r.id
                """).param(documentoId).query().listOfRows();
    }

    /** Los documentos cuyo JSON cita este código (notas de crédito, retenciones, la factura que reemplazó a otra). */
    public List<Map<String, Object>> relacionadoPor(long clienteId, String codigoGeneracion) {
        return db.sql("""
                SELECT r.tipo, r.origen, d.codigo_generacion, """ + VISTA_RELACIONADO + """
                  FROM documento_relacion r JOIN documento d ON d.id = r.documento_id
                 WHERE r.cliente_id = ? AND r.numero_documento = upper(?) ORDER BY d.fecha_emision, d.id
                """).params(clienteId, codigoGeneracion).query().listOfRows();
    }

    public record JsonVigente(long id, long documentoId, String rol, String ruta) {
    }

    /** El JSON vigente del DTE y del evento de invalidación de cada documento del cliente, por id de archivo. */
    public List<JsonVigente> jsonVigentes(long clienteId, long despuesDeId, int limite) {
        return db.sql("""
                SELECT a.id, a.documento_id, a.rol, a.ruta FROM archivo a JOIN documento d ON d.id = a.documento_id
                 WHERE d.cliente_id = ? AND a.vigente AND a.rol IN ('dte_json', 'invalidacion_json') AND a.id > ?
                 ORDER BY a.id LIMIT ?
                """).params(clienteId, despuesDeId, limite)
                .query((rs, n) -> new JsonVigente(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4)))
                .list();
    }

    /** Cuántas relaciones hay y cuántas apuntan a un documento que sí está en la bóveda. */
    public Map<String, Long> resumenRelaciones(long clienteId) {
        Map<String, Object> fila = db.sql("""
                SELECT count(*) AS relaciones, count(d.id) AS relaciones_encontradas,
                       count(*) FILTER (WHERE r.tipo_generacion = 2 AND d.id IS NULL) AS relaciones_sin_documento,
                       count(*) FILTER (WHERE r.tipo = 'documento_relacionado') AS relaciones_documento_relacionado,
                       count(*) FILTER (WHERE r.tipo = 'retencion') AS relaciones_retencion,
                       count(*) FILTER (WHERE r.tipo = 'reemplazo') AS relaciones_reemplazo,
                       (SELECT count(*) FROM documento WHERE cliente_id = :c AND codigo_invalidacion IS NOT NULL)
                           AS codigos_de_invalidacion
                  FROM documento_relacion r
                  LEFT JOIN documento d ON d.cliente_id = r.cliente_id AND d.codigo_generacion = r.numero_documento
                 WHERE r.cliente_id = :c
                """).param("c", clienteId).query().singleRow();
        Map<String, Long> resumen = new java.util.LinkedHashMap<>();
        fila.forEach((clave, valor) -> resumen.put(clave, ((Number) valor).longValue()));
        return resumen;
    }

    // ------------------------------------------------------------------ verificación

    public record ArchivoPorVerificar(
            long id, String rol, String sha256, long tamano, String ruta, long odooMoveId, String codigoGeneracion,
            String versionId) {
    }

    /**
     * Todas las versiones de los archivos de un cliente, por id.
     *
     * @param bucket para traer la versión de S3 de cada uno; null en disco
     */
    public List<ArchivoPorVerificar> archivosPorVerificar(long clienteId, String bucket, long despuesDeId, int limite) {
        return db.sql("""
                SELECT a.id, a.rol, a.sha256, a.tamano, a.ruta, d.odoo_move_id, d.codigo_generacion, c.version_id
                  FROM archivo a JOIN documento d ON d.id = a.documento_id
                  LEFT JOIN copia_s3 c ON c.archivo_id = a.id AND c.bucket = ?::text
                 WHERE d.cliente_id = ? AND a.id > ? ORDER BY a.id LIMIT ?
                """).params(bucket, clienteId, despuesDeId, limite)
                .query((rs, n) -> new ArchivoPorVerificar(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getLong(4), rs.getString(5), rs.getLong(6), rs.getString(7), rs.getString(8))).list();
    }

    /** De esas rutas, las que están en el índice. */
    public Set<String> rutasConocidas(Collection<String> rutas) {
        return new HashSet<>(db.sql("SELECT ruta FROM archivo WHERE ruta = ANY(:rutas)")
                .param("rutas", rutas.toArray(String[]::new)).query(String.class).list());
    }

    public record DocumentoPorVerificar(long id, long odooMoveId, String codigoGeneracion, String estado) {
    }

    /** Los de id de Odoo mayor que {@code desde} y hasta {@code hasta}, incluido. */
    public List<DocumentoPorVerificar> documentosEntre(long clienteId, long desde, long hasta) {
        return db.sql("""
                SELECT id, odoo_move_id, codigo_generacion, estado FROM documento
                 WHERE cliente_id = ? AND odoo_move_id > ? AND odoo_move_id <= ? ORDER BY odoo_move_id
                """).params(clienteId, desde, hasta)
                .query((rs, n) -> new DocumentoPorVerificar(rs.getLong(1), rs.getLong(2), rs.getString(3),
                        rs.getString(4))).list();
    }

    /** Los archivos vigentes de esos mismos documentos, por id de documento. */
    public Map<Long, List<ArchivoIndice>> vigentesEntre(long clienteId, long desde, long hasta) {
        return db.sql("""
                SELECT a.* FROM archivo a JOIN documento d ON d.id = a.documento_id
                 WHERE d.cliente_id = ? AND d.odoo_move_id > ? AND d.odoo_move_id <= ? AND a.vigente
                """).params(clienteId, desde, hasta)
                .query((rs, n) -> Map.entry(rs.getLong("documento_id"), ARCHIVO_MAPPER.mapRow(rs, n))).list().stream()
                .collect(Collectors.groupingBy(Map.Entry::getKey,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
    }

    public static String claveAnomalia(long odooMoveId, String tipo, String rol) {
        return odooMoveId + "|" + tipo + "|" + rol;
    }

    /** Cualquier anomalía que la API encontró al bajar ese archivo. */
    public static String claveAnomaliaDeDescarga(long odooMoveId, String rol) {
        return claveAnomalia(odooMoveId, "*", rol);
    }

    /** Las claves de las anomalías abiertas que encontró la API en esos documentos. */
    public Set<String> anomaliasAbiertasEntre(long clienteId, long desde, long hasta) {
        Set<String> claves = new HashSet<>();
        db.sql("""
                SELECT odoo_move_id, tipo, rol FROM anomalia
                 WHERE cliente_id = ? AND odoo_move_id > ? AND odoo_move_id <= ? AND origen = 'api' AND NOT resuelta
                """).params(clienteId, desde, hasta).query(rs -> {
                    claves.add(claveAnomalia(rs.getLong(1), rs.getString(2), rs.getString(3)));
                    claves.add(claveAnomaliaDeDescarga(rs.getLong(1), rs.getString(3)));
                });
        return claves;
    }

    public long anomaliasAbiertas(long clienteId) {
        return db.sql("SELECT count(*) FROM anomalia WHERE cliente_id = ? AND NOT resuelta").param(clienteId)
                .query(Long.class).single();
    }

    public void anotarDiferencia(long corridaId, String tipo, Long odooMoveId, String codigo, String rol, String ruta,
                                 String detalle) {
        db.sql("""
                INSERT INTO diferencia (corrida_id, tipo, odoo_move_id, codigo_generacion, rol, ruta, detalle)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(corridaId, tipo, odooMoveId, codigo, rol, ruta, detalle).update();
    }

    public void borrarDiferencias(long corridaId) {
        db.sql("DELETE FROM diferencia WHERE corrida_id = ?").param(corridaId).update();
    }

    public List<Map<String, Object>> diferencias(long corridaId, int limite) {
        return db.sql("""
                SELECT tipo, odoo_move_id, codigo_generacion, rol, ruta, detalle
                  FROM diferencia WHERE corrida_id = ? ORDER BY id LIMIT ?
                """).params(corridaId, limite).query().listOfRows();
    }

    // ------------------------------------------------------------------ utilidades

    static Instant instante(ResultSet rs, String columna) throws SQLException {
        OffsetDateTime valor = rs.getObject(columna, OffsetDateTime.class);
        return valor == null ? null : valor.toInstant();
    }

    /** PgJDBC no acepta Instant como parámetro. */
    static OffsetDateTime ts(Instant instante) {
        return instante == null ? null : instante.atOffset(ZoneOffset.UTC);
    }
}
