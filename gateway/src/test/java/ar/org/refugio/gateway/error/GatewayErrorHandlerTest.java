package ar.org.refugio.gateway.error;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import ar.org.refugio.gateway.config.GatewayHardeningProperties;
import ar.org.refugio.gateway.filter.MaxBodySizeFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pruebas unitarias de las ramas de traduccion de errores del Gateway (504, 413, 500 y descripciones)
 * y del limite de tamanio en streaming chunked sin Content-Length (MaxBodySizeFilter).
 */
@Tag("unit")
class GatewayErrorHandlerTest {

    private final JsonErrorWriter writer = new JsonErrorWriter(new ObjectMapper().registerModule(new JavaTimeModule()));
    private final GatewayErrorHandler handler = new GatewayErrorHandler(writer);

    @Test
    void traduceTimeoutDataBufferLimitYErroresInesperadosAlFormatoUnico() {
        MockServerWebExchange exTimeout = MockServerWebExchange.from(MockServerHttpRequest.get("/api/animales").build());
        handler.handle(exTimeout, new RuntimeException(new TimeoutException("read timeout"))).block();
        assertThat(exTimeout.getResponse().getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);

        MockServerWebExchange exRseTimeout = MockServerWebExchange.from(MockServerHttpRequest.get("/api/animales").build());
        handler.handle(exRseTimeout, new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)).block();
        assertThat(exRseTimeout.getResponse().getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT);

        MockServerWebExchange exLimite = MockServerWebExchange.from(MockServerHttpRequest.post("/api/animales").build());
        handler.handle(exLimite, new DataBufferLimitException("max-in-memory")).block();
        assertThat(exLimite.getResponse().getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);

        // Incluso si Netty envuelve un 413 dentro de IOException al abortar un stream chunked, prevalece 413
        MockServerWebExchange exChunkedEnvuelto = MockServerWebExchange.from(MockServerHttpRequest.post("/api/animales").build());
        handler.handle(exChunkedEnvuelto, new IOException("aborted",
                new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "supera el limite"))).block();
        assertThat(exChunkedEnvuelto.getResponse().getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);

        MockServerWebExchange ex500 = MockServerWebExchange.from(MockServerHttpRequest.get("/api/animales").build());
        handler.handle(ex500, new IllegalStateException("fallo inesperado")).block();
        assertThat(ex500.getResponse().getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @Test
    void maxBodySizeFilterPermiteStreamDentroDelLimiteYRechazaStreamChunkedExcesivoCon413() {
        GatewayHardeningProperties props = new GatewayHardeningProperties(
                List.of(), 100L, Duration.ofSeconds(30), List.of("adopciones-cli"), "");
        MaxBodySizeFilter filter = new MaxBodySizeFilter(props, writer);
        DefaultDataBufferFactory factory = new DefaultDataBufferFactory();

        AtomicInteger chunksLeidos = new AtomicInteger();
        GatewayFilterChain chainConsumidor = ex -> ex.getRequest().getBody()
                .doOnNext(buf -> {
                    chunksLeidos.incrementAndGet();
                    DataBufferUtils.release(buf);
                })
                .then();

        // 1) Stream chunked sin Content-Length dentro del limite (60 bytes <= 100) pasa completo
        Flux<DataBuffer> cuerpoValido = Flux.just(
                factory.wrap("a".repeat(30).getBytes(StandardCharsets.UTF_8)),
                factory.wrap("b".repeat(30).getBytes(StandardCharsets.UTF_8)));
        MockServerWebExchange exOk = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/animales").body(cuerpoValido));
        filter.filter(exOk, chainConsumidor).block();
        assertThat(chunksLeidos.get()).isEqualTo(2);

        // 2) Stream chunked sin Content-Length que supera 100 bytes en el segundo chunk -> 413 JSON
        Flux<DataBuffer> cuerpoExcesivo = Flux.just(
                factory.wrap("a".repeat(70).getBytes(StandardCharsets.UTF_8)),
                factory.wrap("b".repeat(70).getBytes(StandardCharsets.UTF_8)));
        MockServerWebExchange ex413 = MockServerWebExchange.from(
                MockServerHttpRequest.post("/api/animales").body(cuerpoExcesivo));
        filter.filter(ex413, chainConsumidor)
                .onErrorResume(err -> handler.handle(ex413, err))
                .block();
        assertThat(ex413.getResponse().getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
    }

    @Test
    void descripcionesEnCastellanoCubrenTodosLosEstadosHabituales() {
        assertThat(JsonErrorWriter.descripcion(HttpStatus.BAD_REQUEST)).isEqualTo("Solicitud invalida");
        assertThat(JsonErrorWriter.descripcion(HttpStatus.METHOD_NOT_ALLOWED)).isEqualTo("Metodo no permitido");
        assertThat(JsonErrorWriter.descripcion(HttpStatus.CONFLICT)).isEqualTo("Conflicto");
        assertThat(JsonErrorWriter.descripcion(HttpStatus.UNSUPPORTED_MEDIA_TYPE)).isEqualTo("Tipo de contenido no soportado");
        assertThat(JsonErrorWriter.descripcion(HttpStatus.TOO_MANY_REQUESTS)).isEqualTo("Too Many Requests");
    }
}
