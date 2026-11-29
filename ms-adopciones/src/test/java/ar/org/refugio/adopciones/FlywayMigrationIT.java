package ar.org.refugio.adopciones;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ar.org.refugio.adopciones.model.EstadoSolicitud;
import ar.org.refugio.adopciones.model.Perfil;
import ar.org.refugio.adopciones.model.Solicitud;
import ar.org.refugio.adopciones.model.TipoVivienda;
import ar.org.refugio.adopciones.repository.PerfilRepository;
import ar.org.refugio.adopciones.repository.SolicitudRepository;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifica que las migraciones Flyway de ms-adopciones se apliquen sobre PostgreSQL 17 real,
 * coincidan con las entidades JPA (ddl-auto: validate) y hagan cumplir las constraints UNIQUE.
 */
@SpringBootTest
@Testcontainers
@Tag("integration")
@TestPropertySource(properties = "adopciones.tareas.habilitadas=false")
class FlywayMigrationIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PerfilRepository perfilRepository;

    @Autowired
    private SolicitudRepository solicitudRepository;

    @Test
    void migracionInicialValidaEntidadesYRestriccionesUnicas() {
        Integer migraciones = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM adopciones.flyway_schema_history WHERE version IN ('1', '2', '3', '4', '5') AND success = true",
                Integer.class);
        assertThat(migraciones).isEqualTo(5);

        Integer tablaShedlock = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'adopciones' AND table_name = 'shedlock'",
                Integer.class);
        assertThat(tablaShedlock).isEqualTo(1);

        LocalDateTime ahora = LocalDateTime.of(2026, 5, 1, 10, 0);
        Perfil perfil = new Perfil("sub-it-1");
        perfil.actualizar("Ana Test", "3515550000", "Cordoba", "Cordoba", "Av Colon 1000",
                TipoVivienda.DEPARTAMENTO, false, false, false, ahora);
        perfilRepository.saveAndFlush(perfil);

        // Bloqueo optimista (@Version en V5): una copia desactualizada falla con OptimisticLockingFailureException
        Perfil copia1 = perfilRepository.findById("sub-it-1").orElseThrow();
        Perfil copia2 = perfilRepository.findById("sub-it-1").orElseThrow();
        copia1.actualizar("Ana Editada 1", "3515550001", "Cordoba", "Cordoba", "Av Colon 1001",
                TipoVivienda.CASA, true, false, false, ahora.plusMinutes(1));
        perfilRepository.saveAndFlush(copia1);
        copia2.actualizar("Ana Editada 2", "3515550002", "Cordoba", "Cordoba", "Av Colon 1002",
                TipoVivienda.CASA, false, false, false, ahora.plusMinutes(2));
        assertThatThrownBy(() -> perfilRepository.saveAndFlush(copia2))
                .isInstanceOf(OptimisticLockingFailureException.class);

        Solicitud primera = Solicitud.pendiente(
                99L, "Toby", "sub-it-1", ahora, 3.5, false, false, List.of("Sin patio"));
        Solicitud guardada = solicitudRepository.saveAndFlush(primera);
        assertThat(guardada.getId()).isNotNull();
        assertThat(guardada.getEventos()).hasSize(1);

        Solicitud duplicada = Solicitud.pendiente(
                99L, "Toby", "sub-it-2", ahora, 2.0, false, false, List.of());
        assertThatThrownBy(() -> solicitudRepository.saveAndFlush(duplicada))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void indicesCompuestosYConsultaDeEventosRecientesFuncionanSobrePostgres17() {
        jdbcTemplate.execute("""
                INSERT INTO adopciones.solicitud (
                    animal_id, animal_nombre, adoptante_id, estado, fecha_creacion,
                    distancia_km, requiere_excepcion, distancia_no_verificada,
                    control_vencido_alertado, version
                )
                SELECT
                    10000 + g,
                    'Animal-' || g,
                    'adoptante-' || (g % 200),
                    'FINALIZADA',
                    TIMESTAMP '2026-01-01 00:00:00' + (g || ' minutes')::interval,
                    5.0, false, false, false, 0
                FROM generate_series(1, 10000) AS g
                """);
        jdbcTemplate.execute("ANALYZE adopciones.solicitud");

        List<String> plan = jdbcTemplate.queryForList("""
                EXPLAIN (ANALYZE, BUFFERS)
                SELECT id, animal_id, estado
                FROM adopciones.solicitud
                WHERE adoptante_id = 'adoptante-7'
                ORDER BY id DESC
                LIMIT 10 OFFSET 0
                """, String.class);
        String textoPlan = String.join("\n", plan);
        assertThat(textoPlan).contains("idx_solicitud_adoptante_id_desc");
        assertThat(textoPlan).doesNotContain("Sort Method");

        LocalDateTime reciente = LocalDateTime.of(2026, 6, 10, 12, 0);
        Solicitud rechazada = Solicitud.rechazadaPorIncompatibilidad(
                77777L, "Rocco", "adoptante-reciente", reciente, "No apto ninios");
        solicitudRepository.saveAndFlush(rechazada);

        List<Solicitud> recientes = solicitudRepository.findRecientesPorEstados(
                EnumSet.of(EstadoSolicitud.RECHAZADA, EstadoSolicitud.CANCELADA, EstadoSolicitud.REVERTIDA),
                reciente.minusHours(1));
        assertThat(recientes).extracting(Solicitud::getAnimalId).contains(77777L);
    }
}
