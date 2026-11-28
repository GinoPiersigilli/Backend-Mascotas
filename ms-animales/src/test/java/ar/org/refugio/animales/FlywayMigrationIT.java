package ar.org.refugio.animales;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ar.org.refugio.animales.model.Animal;
import ar.org.refugio.animales.model.Especie;
import ar.org.refugio.animales.model.Tamanio;
import ar.org.refugio.animales.repository.AnimalRepository;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifica que las migraciones Flyway de ms-animales se apliquen sobre PostgreSQL 17 real
 * y coincidan exactamente con las entidades JPA (ddl-auto: validate).
 */
@SpringBootTest
@Testcontainers
@Tag("integration")
class FlywayMigrationIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17-alpine");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AnimalRepository animalRepository;

    @Test
    void migracionInicialValidaEntidadesYPermitePersistir() {
        Integer migraciones = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM animales.flyway_schema_history WHERE version IN ('1', '2', '3') AND success = true",
                Integer.class);
        assertThat(migraciones).isEqualTo(3);

        Animal guardado = animalRepository.saveAndFlush(new Animal(
                "Luna", Especie.PERRO, 24, Tamanio.MEDIANO, null, true, true, false));
        assertThat(guardado.getId()).isNotNull();
        guardado.cambiarEstadoPorProceso(ar.org.refugio.animales.model.EstadoAnimal.RESERVADO,
                java.time.LocalDateTime.of(2026, 5, 1, 10, 0), 42L);
        animalRepository.saveAndFlush(guardado);
        assertThat(animalRepository.findById(guardado.getId())).get()
                .extracting(Animal::getSolicitudActivaId).isEqualTo(42L);
    }

    @Test
    void listadoPaginadoUsaIndiceCompuestoSinSortCon10000Filas() {
        jdbcTemplate.execute("""
                INSERT INTO animales.animal (
                    nombre, especie, edad_meses, tamanio, necesidades_especiales,
                    apto_ninios, apto_otros_animales, requiere_espacio_exterior,
                    estado, motivo_no_disponible, fecha_alta, fecha_actualizacion, version
                )
                SELECT
                    'Animal-' || g,
                    (ARRAY['PERRO', 'GATO', 'OTRO'])[1 + (g % 3)],
                    (g % 120) + 1,
                    (ARRAY['PEQUENIO', 'MEDIANO', 'GRANDE'])[1 + (g % 3)],
                    NULL,
                    (g % 2 = 0),
                    (g % 3 = 0),
                    (g % 4 = 0),
                    CASE
                        WHEN g > 9500 THEN 'DISPONIBLE'
                        WHEN g % 10 = 0 THEN 'NO_DISPONIBLE'
                        WHEN g % 20 = 1 THEN 'EN_ADAPTACION'
                        WHEN g % 20 = 2 THEN 'RESERVADO'
                        ELSE 'ADOPTADO'
                    END,
                    NULL,
                    NOW() - (g || ' minutes')::interval,
                    NOW() - (g || ' minutes')::interval,
                    0
                FROM generate_series(1, 10000) AS g
                """);
        jdbcTemplate.execute("ANALYZE animales.animal");

        List<String> planLineas = jdbcTemplate.queryForList("""
                EXPLAIN (ANALYZE, BUFFERS)
                SELECT * FROM animales.animal
                WHERE estado = 'DISPONIBLE' AND especie = 'PERRO'
                ORDER BY id ASC
                LIMIT 50
                """, String.class);
        String plan = String.join("\n", planLineas);
        System.out.println("=== EXPLAIN animales DESPUES (V3, LIMIT 50) ===\n" + plan + "\n==============================================");

        assertThat(plan).contains("idx_animal_estado_especie_id");
        assertThat(plan).doesNotContain("Sort");
    }
}
