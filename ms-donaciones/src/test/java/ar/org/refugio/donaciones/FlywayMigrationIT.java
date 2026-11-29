package ar.org.refugio.donaciones;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ar.org.refugio.donaciones.model.Donacion;
import ar.org.refugio.donaciones.repository.DonacionRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Verifica que las migraciones Flyway de ms-donaciones se apliquen sobre PostgreSQL 17 real,
 * coincidan con la entidad JPA (ddl-auto: validate) y hagan cumplir las constraints UNIQUE.
 */
@SpringBootTest
@Testcontainers
@Tag("integration")
@TestPropertySource(properties = "donaciones.tareas.habilitadas=false")
class FlywayMigrationIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DonacionRepository donacionRepository;

    @Test
    void migracionInicialValidaEntidadYRestriccionesUnicas() {
        Integer migraciones = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM donaciones.flyway_schema_history WHERE version IN ('1', '2', '3', '4', '5') AND success = true",
                Integer.class);
        assertThat(migraciones).isEqualTo(5);

        Integer tablaShedlock = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = 'donaciones' AND table_name = 'shedlock'",
                Integer.class);
        assertThat(tablaShedlock).isEqualTo(1);

        LocalDateTime ahora = LocalDateTime.of(2026, 5, 1, 10, 0);
        Donacion primera = new Donacion(
                "ref-it-1", "donante-1", new BigDecimal("500.00"), "pref-1", "https://mp.test/pay",
                ahora, "idem-it-1", "hash-500");
        Donacion guardada = donacionRepository.saveAndFlush(primera);
        assertThat(guardada.getId()).isNotNull();

        Donacion duplicada = new Donacion(
                "ref-it-1", "donante-2", new BigDecimal("100.00"), "pref-2", "https://mp.test/pay2", ahora);
        assertThatThrownBy(() -> donacionRepository.saveAndFlush(duplicada))
                .isInstanceOf(DataIntegrityViolationException.class);

        Donacion mismaClaveIdempotencia = new Donacion(
                "ref-it-2", "donante-1", new BigDecimal("500.00"), "pref-3", "https://mp.test/pay3",
                ahora, "idem-it-1", "hash-500");
        assertThatThrownBy(() -> donacionRepository.saveAndFlush(mismaClaveIdempotencia))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Reserva en vuelo con link_pago NULL queda excluida del listado paginado sobre PostgreSQL 17
        donacionRepository.saveAndFlush(new Donacion(
                "ref-it-reserva", "donante-1", new BigDecimal("250.00"), null, null,
                ahora, "idem-it-reserva", "hash-250"));
        assertThat(donacionRepository.findByDonanteIdAndLinkPagoIsNotNull(
                "donante-1", PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "id"))).getContent())
                .extracting(Donacion::getReferencia)
                .containsExactly("ref-it-1");
    }

    @Test
    void indiceCompuestoDePaginacionPorDonanteEvitaSortEnPostgres17() {
        jdbcTemplate.execute("""
                INSERT INTO donaciones.donacion (
                    referencia, donante_id, monto, moneda, estado,
                    fecha_creacion, fecha_actualizacion, preferencia_id, link_pago, version
                )
                SELECT
                    'ref-bench-' || g,
                    'donante-bench-' || (g % 200),
                    1000.00, 'ARS', 'CONFIRMADA',
                    TIMESTAMP '2026-01-01 00:00:00' + (g || ' minutes')::interval,
                    TIMESTAMP '2026-01-01 00:05:00' + (g || ' minutes')::interval,
                    'pref-' || g,
                    'https://mp.test/checkout/' || g,
                    0
                FROM generate_series(1, 10000) AS g
                """);
        jdbcTemplate.execute("ANALYZE donaciones.donacion");

        List<String> plan = jdbcTemplate.queryForList("""
                EXPLAIN (ANALYZE, BUFFERS)
                SELECT id, referencia, monto, estado
                FROM donaciones.donacion
                WHERE donante_id = 'donante-bench-7' AND link_pago IS NOT NULL
                ORDER BY id DESC
                LIMIT 10 OFFSET 0
                """, String.class);
        String textoPlan = String.join("\n", plan);
        assertThat(textoPlan).contains("idx_donacion_donante_id_desc");
        assertThat(textoPlan).doesNotContain("Sort Method");
    }
}
