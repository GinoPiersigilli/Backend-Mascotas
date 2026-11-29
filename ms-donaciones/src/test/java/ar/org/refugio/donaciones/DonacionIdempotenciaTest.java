package ar.org.refugio.donaciones;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import ar.org.refugio.donaciones.client.MercadoPagoClient;
import ar.org.refugio.donaciones.model.Donacion;
import ar.org.refugio.donaciones.repository.DonacionRepository;
import ar.org.refugio.donaciones.service.DonacionService;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifica Idempotency-Key opcional en POST /api/donaciones (ADR-18):
 * - misma clave y mismo monto (incluso 500 vs 500.00): devuelve la misma donacion sin cobrar dos veces;
 * - misma clave y distinto monto: responde 409 Conflict con ErrorResponse;
 * - distinto donante con la misma clave: aislamiento por donante (sin fuga IDOR);
 * - clave demasiado larga: 400 Bad Request;
 * - sin clave: se crean donaciones independientes (retrocompatibilidad).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Tag("integration")
class DonacionIdempotenciaTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private DonacionRepository repository;

    @Autowired
    private DonacionService donacionService;

    @MockitoBean
    private MercadoPagoClient mercadoPago;

    private static RequestPostProcessor adoptante(String sub) {
        return jwt().jwt(j -> j.subject(sub)).authorities(new SimpleGrantedAuthority("ROLE_ADOPTANTE"));
    }

    private static RequestPostProcessor coordinador() {
        return jwt().jwt(j -> j.subject("coord-1")).authorities(new SimpleGrantedAuthority("ROLE_COORDINADOR"));
    }

    @BeforeEach
    void setUp() {
        repository.deleteAll();
        reset(mercadoPago);
        when(mercadoPago.crearCobro(anyString(), any(), anyString()))
                .thenReturn(new MercadoPagoClient.Cobro("pref-idem", "https://mp.test/checkout?pref_id=pref-idem"));
    }

    @Test
    void mismaClaveYMismoMontoDevuelvenMismaDonacionSinCobrarDosVeces() throws Exception {
        String primera = mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                        .header("Idempotency-Key", "idem-key-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":500}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.verificado").value(false))
                .andReturn().getResponse().getContentAsString();
        long id1 = ((Number) JsonPath.read(primera, "$.id")).longValue();

        String reintento = mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                        .header("Idempotency-Key", "idem-key-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":500.00}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(id1))
                .andExpect(jsonPath("$.verificado").value(false))
                .andExpect(jsonPath("$.linkPago").value("https://mp.test/checkout?pref_id=pref-idem"))
                .andReturn().getResponse().getContentAsString();

        assertThat(reintento).isEqualTo(primera);
        assertThat(repository.count()).isEqualTo(1);
        verify(mercadoPago, times(1)).crearCobro(anyString(), any(), anyString());
    }

    @Test
    void dosPostSimultaneosConMismaClaveSoloLlamanUnaVezAMercadoPago() throws Exception {
        CountDownLatch enMercadoPago = new CountDownLatch(1);
        CountDownLatch soltarMercadoPago = new CountDownLatch(1);
        when(mercadoPago.crearCobro(anyString(), any(), anyString())).thenAnswer(inv -> {
            enMercadoPago.countDown();
            soltarMercadoPago.await(2, TimeUnit.SECONDS);
            return new MercadoPagoClient.Cobro("pref-conc", "https://mp.test/checkout?pref_id=pref-conc");
        });

        CountDownLatch arranque = new CountDownLatch(2);
        Callable<org.springframework.test.web.servlet.MvcResult> peticion = () -> {
            arranque.countDown();
            arranque.await(5, TimeUnit.SECONDS);
            return mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                            .header("Idempotency-Key", "idem-concurrente-1")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":500}"))
                    .andReturn();
        };

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<org.springframework.test.web.servlet.MvcResult> f1 = pool.submit(peticion);
            Future<org.springframework.test.web.servlet.MvcResult> f2 = pool.submit(peticion);

            assertThat(enMercadoPago.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(200);
            soltarMercadoPago.countDown();

            var r1 = f1.get(10, TimeUnit.SECONDS);
            var r2 = f2.get(10, TimeUnit.SECONDS);
            List<Integer> estados = List.of(r1.getResponse().getStatus(), r2.getResponse().getStatus());
            assertThat(estados).containsExactlyInAnyOrder(201, 409);

            String ganadora = r1.getResponse().getStatus() == 201
                    ? r1.getResponse().getContentAsString()
                    : r2.getResponse().getContentAsString();
            String reintento = mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                            .header("Idempotency-Key", "idem-concurrente-1")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":500}"))
                    .andExpect(status().isCreated())
                    .andReturn().getResponse().getContentAsString();
            assertThat(reintento).isEqualTo(ganadora);
        }

        assertThat(repository.count()).isEqualTo(1);
        verify(mercadoPago, times(1)).crearCobro(anyString(), any(), anyString());
    }

    @Test
    void mismaClaveConDistintoMontoResponde409() throws Exception {
        mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                        .header("Idempotency-Key", "idem-key-2")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":500}"))
                .andExpect(status().isCreated());

        mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                        .header("Idempotency-Key", "idem-key-2")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":750}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.error").value("Conflicto"))
                .andExpect(jsonPath("$.path").value("/api/donaciones"));

        assertThat(repository.count()).isEqualTo(1);
        verify(mercadoPago, times(1)).crearCobro(anyString(), any(), anyString());
    }

    @Test
    void laClaveEstaAcotadaPorDonanteYNoFiltraDatosAjenos() throws Exception {
        String deAna = mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                        .header("Idempotency-Key", "clave-compartida")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":500}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        long idAna = ((Number) JsonPath.read(deAna, "$.id")).longValue();

        String deBeto = mvc.perform(post("/api/donaciones").with(adoptante("beto"))
                        .header("Idempotency-Key", "clave-compartida")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":300}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.donanteId").value("beto"))
                .andReturn().getResponse().getContentAsString();
        long idBeto = ((Number) JsonPath.read(deBeto, "$.id")).longValue();

        assertThat(idBeto).isNotEqualTo(idAna);
        assertThat(repository.count()).isEqualTo(2);
        verify(mercadoPago, times(2)).crearCobro(anyString(), any(), anyString());
    }

    @Test
    void sinClaveCreaDonacionesIndependientesYClaveExcesivaResponde400() throws Exception {
        mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":100}"))
                .andExpect(status().isCreated());
        mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":100}"))
                .andExpect(status().isCreated());
        assertThat(repository.count()).isEqualTo(2);

        String claveLarga = "k".repeat(129);
        mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                        .header("Idempotency-Key", claveLarga)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    void reservaEnVueloNoSeExponeEnListadosNiEnDetalleSinLinkPago() throws Exception {
        CountDownLatch enMercadoPago = new CountDownLatch(1);
        CountDownLatch soltarMercadoPago = new CountDownLatch(1);
        when(mercadoPago.crearCobro(anyString(), any(), anyString())).thenAnswer(inv -> {
            enMercadoPago.countDown();
            soltarMercadoPago.await(5, TimeUnit.SECONDS);
            return new MercadoPagoClient.Cobro("pref-iso", "https://mp.test/checkout?pref_id=pref-iso");
        });

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<org.springframework.test.web.servlet.MvcResult> enVuelo = pool.submit(() ->
                    mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                                    .header("Idempotency-Key", "idem-vuelo-aislado")
                                    .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":500}"))
                            .andReturn());

            assertThat(enMercadoPago.await(5, TimeUnit.SECONDS)).isTrue();
            Donacion reserva = repository.findByDonanteIdAndIdempotencyKey("ana", "idem-vuelo-aislado").orElseThrow();
            assertThat(reserva.tieneLinkPago()).isFalse();

            // Ni el donante ni el Coordinador ven filas con linkPago null durante la llamada a Mercado Pago
            mvc.perform(get("/api/donaciones").with(adoptante("ana")))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-Total-Count", "0"))
                    .andExpect(jsonPath("$.length()").value(0));

            mvc.perform(get("/api/donaciones").with(coordinador()))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-Total-Count", "0"))
                    .andExpect(jsonPath("$.length()").value(0));

            mvc.perform(get("/api/donaciones/{id}", reserva.getId()).with(adoptante("ana")))
                    .andExpect(status().isNotFound());

            soltarMercadoPago.countDown();
            assertThat(enVuelo.get(5, TimeUnit.SECONDS).getResponse().getStatus()).isEqualTo(201);

            mvc.perform(get("/api/donaciones").with(adoptante("ana")))
                    .andExpect(status().isOk())
                    .andExpect(header().string("X-Total-Count", "1"))
                    .andExpect(jsonPath("$[0].linkPago").value("https://mp.test/checkout?pref_id=pref-iso"));
        }
    }

    @Test
    void reservaHuerfanaExpiradaSeReemplazaAlReintentarYSeLimpiaEnTarea() throws Exception {
        LocalDateTime haceDiezMinutos = LocalDateTime.now().minusMinutes(10);
        repository.saveAndFlush(new Donacion(
                "ref-huerfana-1", "ana", new BigDecimal("500.00"), null, null,
                haceDiezMinutos, "idem-expirada-1", "hash-viejo"));
        repository.saveAndFlush(new Donacion(
                "ref-huerfana-2", "beto", new BigDecimal("300.00"), null, null,
                haceDiezMinutos, "idem-expirada-2", "hash-viejo-2"));

        // Reintentar la clave cuya reserva huerfana expiro (> 2m) reemplaza la fila y crea el cobro
        mvc.perform(post("/api/donaciones").with(adoptante("ana"))
                        .header("Idempotency-Key", "idem-expirada-1")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"monto\":500}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.linkPago").value("https://mp.test/checkout?pref_id=pref-idem"));

        // La limpieza programada elimina la otra reserva huerfana expirada sin tocar la donacion valida
        int eliminadas = donacionService.limpiarReservasExpiradas();
        assertThat(eliminadas).isEqualTo(1);
        assertThat(repository.count()).isEqualTo(1);
        verify(mercadoPago, times(1)).crearCobro(anyString(), any(), anyString());
    }
}
