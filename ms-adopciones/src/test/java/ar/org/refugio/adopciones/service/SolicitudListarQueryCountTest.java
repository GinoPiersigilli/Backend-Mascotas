package ar.org.refugio.adopciones.service;

import jakarta.persistence.EntityManagerFactory;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import ar.org.refugio.adopciones.dto.SolicitudResponse;
import ar.org.refugio.adopciones.model.Solicitud;
import ar.org.refugio.adopciones.repository.SolicitudRepository;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifica que {@link SolicitudService#listar} no incurra en el problema N+1 al leer
 * {@code Solicitud.observaciones} (carga en lotes con {@code @BatchSize(size = 50)}).
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@Tag("integration")
class SolicitudListarQueryCountTest {

    @Autowired
    private SolicitudService solicitudService;

    @Autowired
    private SolicitudRepository solicitudRepository;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @BeforeEach
    void limpiar() {
        solicitudRepository.deleteAll();
    }

    @Test
    void listarSolicitudesNoCreceLinealmenteEnQueriesConN() {
        Statistics stats = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);

        sembrarSolicitudes(5);
        long queriesCon5 = medirQueriesAlListar(stats, 5);

        solicitudRepository.deleteAll();
        sembrarSolicitudes(25);
        long queriesCon25 = medirQueriesAlListar(stats, 25);

        // Con @BatchSize(size = 50): 1 query para solicitud + 1 query en lote para solicitud_observacion.
        // Sin @BatchSize serian 6 queries para N=5 y 26 queries para N=25.
        assertThat(queriesCon5).isEqualTo(2);
        assertThat(queriesCon25).isEqualTo(2);
    }

    private void sembrarSolicitudes(int cantidad) {
        LocalDateTime ahora = LocalDateTime.of(2026, 6, 1, 10, 0);
        for (int i = 1; i <= cantidad; i++) {
            Solicitud s = Solicitud.pendiente(
                    (long) i,
                    "Animal-" + i,
                    "adoptante-" + i,
                    ahora.plusMinutes(i),
                    12.5,
                    false,
                    false,
                    List.of("Sin patio", "Observacion " + i)
            );
            solicitudRepository.save(s);
        }
        solicitudRepository.flush();
    }

    private long medirQueriesAlListar(Statistics stats, int esperadas) {
        stats.clear();
        Page<SolicitudResponse> pagina = solicitudService.listar(
                new Usuario("coordinador-1", true), null, null,
                PageRequest.of(0, 50, Sort.by(Sort.Direction.DESC, "id")));
        assertThat(pagina.getContent()).hasSize(esperadas);
        assertThat(pagina.getContent()).allSatisfy(r -> assertThat(r.observaciones()).hasSize(2));
        return stats.getPrepareStatementCount();
    }
}
