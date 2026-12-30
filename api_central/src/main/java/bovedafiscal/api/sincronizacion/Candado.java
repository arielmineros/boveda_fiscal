package bovedafiscal.api.sincronizacion;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import org.springframework.dao.DataAccessResourceFailureException;

/**
 * Candado de Postgres (advisory lock) por cliente: nunca corren dos sincronizaciones a la vez del mismo cliente,
 * aunque haya dos instancias de la API. Vive en su propia conexión; si el proceso muere, Postgres lo suelta solo.
 */
final class Candado {

    /** Primer número del candado: separa los de la bóveda de cualquier otro que use la base. */
    private static final int ESPACIO = 7262;

    private final Connection conexion;
    private final AtomicBoolean suelto = new AtomicBoolean();

    private Candado(Connection conexion) {
        this.conexion = conexion;
    }

    static Optional<Candado> tomar(DataSource datos, long clienteId) {
        try {
            Connection conexion = datos.getConnection();
            try (PreparedStatement consulta = conexion.prepareStatement("SELECT pg_try_advisory_lock(?, ?)")) {
                consulta.setInt(1, ESPACIO);
                consulta.setInt(2, Math.toIntExact(clienteId));
                try (ResultSet fila = consulta.executeQuery()) {
                    if (fila.next() && fila.getBoolean(1)) {
                        return Optional.of(new Candado(conexion));
                    }
                }
            } catch (SQLException | RuntimeException e) {
                conexion.close();
                throw e;
            }
            conexion.close();
            return Optional.empty();
        } catch (SQLException e) {
            throw new DataAccessResourceFailureException("No se pudo tomar el candado del cliente", e);
        }
    }

    void soltar() {
        if (!suelto.compareAndSet(false, true)) {
            return;
        }
        // la conexión vuelve al pool: hay que soltarlo explícitamente
        try (conexion; Statement sentencia = conexion.createStatement()) {
            sentencia.execute("SELECT pg_advisory_unlock_all()");
        } catch (SQLException e) {
            // si la conexión está rota, Postgres ya soltó el candado al cerrarse la sesión
        }
    }
}
