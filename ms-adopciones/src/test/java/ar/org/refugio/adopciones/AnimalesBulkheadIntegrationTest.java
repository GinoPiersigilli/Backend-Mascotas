package ar.org.refugio.adopciones;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import ar.org.refugio.adopciones.client.GeorefClient;
import ar.org.refugio.adopciones.client.ServiceTokenProvider;
import ar.org.refugio.adopciones.repository.PerfilRepository;
import ar.org.refugio.adopciones.repository.SolicitudRepository;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifica que un ms-animales lento (2,9 s) bajo 10 aprobaciones simultaneas no agote el pool
 * HikariCP (10 conexiones): el Bulkhead (6) rechaza rapido con 503 el excedente y GET /api/solicitudes
 * sigue respondiendo 200 sin bloquearse (ADR-32).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Tag("integration")
class AnimalesBulkheadIntegrationTest {

    private static HttpServer animalesLentoServer;
    private static volatile CountDownLatch llegadasAAnimales;
    private static final AtomicInteger putsRecibidos = new AtomicInteger();

    @BeforeAll
    static void iniciarServidorAnimales() throws Exception {
        animalesLentoServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        animalesLentoServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        animalesLentoServer.createContext("/internal/animales/", ex -> {
            String path = ex.getRequestURI().getPath();
            String[] partes = path.split("/");
            long animalId = Long.parseLong(partes[3]);
            if ("PUT".equals(ex.getRequestMethod())) {
                putsRecibidos.incrementAndGet();
                if (llegadasAAnimales != null) {
                    llegadasAAnimales.countDown();
                }
                try {
                    Thread.sleep(2900);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                byte[] body = ("""
                        {"id":%d,"nombre":"Animal-%d","especie":"PERRO","edadMeses":24,"tamanio":"MEDIANO",
                         "aptoNinios":true,"aptoOtrosAnimales":true,"requiereEspacioExterior":false,"estado":"RESERVADO"}
                        """.formatted(animalId, animalId)).getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, body.length);
                ex.getResponseBody().write(body);
                ex.close();
                return;
            }
            byte[] body = ("""
                    {"id":%d,"nombre":"Animal-%d","especie":"PERRO","edadMeses":24,"tamanio":"MEDIANO",
                     "aptoNinios":true,"aptoOtrosAnimales":true,"requiereEspacioExterior":false,"estado":"DISPONIBLE"}
                    """.formatted(animalId, animalId)).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        animalesLentoServer.start();
    }

    @AfterAll
    static void detenerServidorAnimales() {
        if (animalesLentoServer != null) {
            animalesLentoServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void configurar(DynamicPropertyRegistry registry) {
        registry.add("adopciones.integraciones.animales.base-url",
                () -> "http://127.0.0.1:" + animalesLentoServer.getAddress().getPort());
        registry.add("adopciones.integraciones.animales.read-timeout", () -> "5s");
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "10");
        registry.add("spring.datasource.hikari.connection-timeout", () -> "1500");
    }

    @Autowired
    private MockMvc mvc;
    @Autowired
    private SolicitudRepository solicitudRepository;
    @Autowired
    private PerfilRepository perfilRepository;

    @MockitoBean
    private ServiceTokenProvider tokenProvider;
    @MockitoBean
    private GeorefClient georefClient;

    private static final String PERFIL_OK = """
            {"nombreCompleto":"Laura Paz","telefono":"3515551111","provincia":"Cordoba","localidad":"Cordoba",
             "direccion":"Av Colon 1000","tipoVivienda":"CASA","tienePatio":true,
             "hayNinios":false,"hayOtrosAnimales":false}""";

    private static RequestPostProcessor adoptante(String sub) {
        return jwt().jwt(j -> j.subject(sub)).authorities(new SimpleGrantedAuthority("ROLE_ADOPTANTE"));
    }

    private static RequestPostProcessor coordinador() {
        return jwt().jwt(j -> j.subject("coord-bh")).authorities(new SimpleGrantedAuthority("ROLE_COORDINADOR"));
    }

    @BeforeEach
    void setUp() {
        solicitudRepository.deleteAll();
        perfilRepository.deleteAll();
        putsRecibidos.set(0);
        when(tokenProvider.obtenerToken()).thenReturn("token-servicio");
        when(georefClient.geolocalizar(any(), any(), any())).thenReturn(Optional.empty());
    }

    @Test
    void animalesLentoCon10AprobacionesNoBloqueaLecturasYRechazaExcedenteCon503Rapido() throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            String sub = "adop-bh-" + i;
            mvc.perform(put("/api/adoptantes/me/perfil").with(adoptante(sub))
                            .contentType(MediaType.APPLICATION_JSON).content(PERFIL_OK))
                    .andExpect(status().isOk());
            String resp = mvc.perform(post("/api/solicitudes").with(adoptante(sub))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"animalId\":" + i + "}"))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            ids.add(((Number) JsonPath.read(resp, "$.id")).longValue());
        }

        llegadasAAnimales = new CountDownLatch(6);
        CountDownLatch arranque = new CountDownLatch(10);

        record Resultado(int status, long duracionMs) {
        }

        try (ExecutorService pool = Executors.newFixedThreadPool(10)) {
            List<Future<Resultado>> futuros = new ArrayList<>();
            for (Long id : ids) {
                futuros.add(pool.submit(() -> {
                    arranque.countDown();
                    arranque.await(5, TimeUnit.SECONDS);
                    long inicio = System.nanoTime();
                    int st = mvc.perform(post("/api/solicitudes/{id}/aprobar", id).with(coordinador()))
                            .andReturn().getResponse().getStatus();
                    long duracionMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicio);
                    return new Resultado(st, duracionMs);
                }));
            }

            // Esperar a que las 6 llamadas permitidas lleguen a ms-animales (lento 2,9s)
            assertThat(llegadasAAnimales.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(150);

            // Mientras ms-animales retiene las 6 mutaciones lentas en el Bulkhead, tanto las lecturas locales
            // (GET /api/solicitudes) como el alta de una nueva solicitud que consulta AnimalesClient.obtener()
            // responden rapido sin consumir permisos del Bulkhead de mutaciones ni agotar HikariCP
            long inicioGet = System.nanoTime();
            mvc.perform(get("/api/solicitudes").with(coordinador()))
                    .andExpect(status().isOk());
            long duracionGetMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicioGet);
            assertThat(duracionGetMs).isLessThan(1200L);

            String nuevoAdoptante = "adop-bh-11";
            mvc.perform(put("/api/adoptantes/me/perfil").with(adoptante(nuevoAdoptante))
                            .contentType(MediaType.APPLICATION_JSON).content(PERFIL_OK))
                    .andExpect(status().isOk());
            long inicioPost = System.nanoTime();
            mvc.perform(post("/api/solicitudes").with(adoptante(nuevoAdoptante))
                            .contentType(MediaType.APPLICATION_JSON).content("{\"animalId\":11}"))
                    .andExpect(status().isCreated());
            long duracionPostMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicioPost);
            assertThat(duracionPostMs).isLessThan(1200L);

            List<Resultado> resultados = new ArrayList<>();
            for (Future<Resultado> f : futuros) {
                resultados.add(f.get(15, TimeUnit.SECONDS));
            }

            long ok = resultados.stream().filter(r -> r.status() == 200).count();
            List<Resultado> rechazadas = resultados.stream().filter(r -> r.status() == 503).toList();

            assertThat(ok).isEqualTo(6);
            assertThat(rechazadas).hasSize(4);
            assertThat(rechazadas).allSatisfy(r -> assertThat(r.duracionMs()).isLessThan(1200L));
            assertThat(putsRecibidos.get()).isEqualTo(6);
        }
    }
}
