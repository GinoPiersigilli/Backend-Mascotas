package ar.org.refugio.adopciones.client;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import ar.org.refugio.common.error.ErrorResponse;
import ar.org.refugio.common.exception.ConflictoException;
import ar.org.refugio.common.exception.RecursoNoEncontradoException;
import ar.org.refugio.common.exception.ServicioNoDisponibleException;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Cliente de la API interna de ms-animales (CONTRATOS.md, seccion 6.2).
 *
 * Traduce las respuestas de Animales a las excepciones propias de Adopciones, para que este
 * servicio nunca devuelva la excepcion original de otro (CONTRATOS.md, seccion 4):
 * 404 -> RecursoNoEncontrado, 409 -> Conflicto (con el mensaje de Animales),
 * error de red, timeout, 5xx, 401/403 o respuesta ilegible -> ServicioNoDisponible (503).
 */
public class AnimalesClient {

    private static final Logger log = LoggerFactory.getLogger(AnimalesClient.class);
    private static final int TAMANIO_LOTE = 100;
    private static final ParameterizedTypeReference<List<AnimalDto>> LISTA_ANIMALES =
            new ParameterizedTypeReference<>() { };

    private final RestClient restClient;
    private final ServiceTokenProvider tokenProvider;
    private final CircuitBreaker circuitBreaker;
    private final Retry retryConsulta;
    private final Bulkhead bulkhead;

    public AnimalesClient(RestClient restClient, ServiceTokenProvider tokenProvider) {
        this(restClient, tokenProvider, CircuitBreaker.of("animales", CircuitBreakerConfig.custom()
                .recordExceptions(ServicioNoDisponibleException.class)
                .build()), sinReintento(), bulkheadPorDefecto());
    }

    public AnimalesClient(RestClient restClient, ServiceTokenProvider tokenProvider, CircuitBreaker circuitBreaker) {
        this(restClient, tokenProvider, circuitBreaker, sinReintento(), bulkheadPorDefecto());
    }

    public AnimalesClient(RestClient restClient, ServiceTokenProvider tokenProvider,
                          CircuitBreaker circuitBreaker, Retry retryConsulta) {
        this(restClient, tokenProvider, circuitBreaker, retryConsulta, bulkheadPorDefecto());
    }

    public AnimalesClient(RestClient restClient, ServiceTokenProvider tokenProvider,
                          CircuitBreaker circuitBreaker, Retry retryConsulta, Bulkhead bulkhead) {
        this.restClient = restClient;
        this.tokenProvider = tokenProvider;
        this.circuitBreaker = circuitBreaker;
        this.retryConsulta = retryConsulta;
        this.bulkhead = bulkhead;
    }

    private static Retry sinReintento() {
        return Retry.of("animales-sin-retry", RetryConfig.custom().maxAttempts(1).build());
    }

    private static Bulkhead bulkheadPorDefecto() {
        return Bulkhead.of("animales-default", BulkheadConfig.custom()
                .maxConcurrentCalls(6)
                .maxWaitDuration(Duration.ZERO)
                .build());
    }

    /**
     * Precalienta el token de servicio antes de abrir una transaccion de base de datos,
     * para evitar un POST bloqueante a Keycloak mientras se retiene la conexion SQL.
     */
    public void asegurarToken() {
        tokenProvider.obtenerToken();
    }

    public AnimalDto obtener(Long animalId) {
        return ejecutarConCircuitoYReintento(() -> consultarAnimal(animalId));
    }

    /** Consulta varios animales en lote (hasta 100 por llamada HTTP) para el reconciliador. */
    public Map<Long, AnimalDto> obtenerVarios(Collection<Long> animalIds) {
        if (animalIds == null || animalIds.isEmpty()) {
            return Map.of();
        }
        List<Long> unicos = animalIds.stream().filter(Objects::nonNull).distinct().toList();
        Map<Long, AnimalDto> resultado = new LinkedHashMap<>();
        for (int i = 0; i < unicos.size(); i += TAMANIO_LOTE) {
            List<Long> lote = unicos.subList(i, Math.min(i + TAMANIO_LOTE, unicos.size()));
            List<AnimalDto> recibidos = ejecutarConCircuitoYReintento(() -> consultarAnimalesEnLote(lote));
            for (AnimalDto dto : recibidos) {
                if (dto != null && dto.id() != null) {
                    resultado.put(dto.id(), dto);
                }
            }
        }
        return resultado;
    }

    private List<AnimalDto> consultarAnimalesEnLote(List<Long> ids) {
        String idsParam = ids.stream().map(String::valueOf).collect(Collectors.joining(","));
        try {
            List<AnimalDto> animales = restClient.get()
                    .uri(uriBuilder -> uriBuilder.path("/internal/animales").queryParam("ids", idsParam).build())
                    .headers(h -> h.setBearerAuth(tokenProvider.obtenerToken()))
                    .retrieve()
                    .body(LISTA_ANIMALES);
            if (animales == null) {
                throw new ServicioNoDisponibleException("El servicio de Animales devolvio una respuesta inesperada");
            }
            return animales;
        } catch (RestClientResponseException e) {
            throw traducir(e, null);
        } catch (RestClientException e) {
            log.warn("Animales no responde al consultar lote de {} animales: {}", ids.size(), e.getMessage());
            throw new ServicioNoDisponibleException("El servicio de Animales no responde", e);
        }
    }

    private AnimalDto consultarAnimal(Long animalId) {
        try {
            AnimalDto animal = restClient.get()
                    .uri("/internal/animales/{id}", animalId)
                    .headers(h -> h.setBearerAuth(tokenProvider.obtenerToken()))
                    .retrieve()
                    .body(AnimalDto.class);
            if (animal == null || animal.estado() == null) {
                throw new ServicioNoDisponibleException("El servicio de Animales devolvio una respuesta inesperada");
            }
            return animal;
        } catch (RestClientResponseException e) {
            throw traducir(e, animalId);
        } catch (RestClientException e) {
            log.warn("Animales no responde al consultar el animal {}: {}", animalId, e.getMessage());
            throw new ServicioNoDisponibleException("El servicio de Animales no responde", e);
        }
    }

    /** Pide a Animales una transicion de estado; Animales decide si es valida. */
    public AnimalDto cambiarEstado(Long animalId, EstadoAnimal nuevoEstado) {
        return cambiarEstado(animalId, nuevoEstado, null);
    }

    /** Pide a Animales una transicion de estado enviando solicitudId para idempotencia (WS-3). */
    public AnimalDto cambiarEstado(Long animalId, EstadoAnimal nuevoEstado, Long solicitudId) {
        return ejecutarConBulkheadYCircuito(() -> solicitarCambioDeEstado(animalId, nuevoEstado, solicitudId));
    }

    private AnimalDto solicitarCambioDeEstado(Long animalId, EstadoAnimal nuevoEstado, Long solicitudId) {
        Map<String, Object> cuerpo = solicitudId == null
                ? Map.of("nuevoEstado", nuevoEstado.name())
                : Map.of("nuevoEstado", nuevoEstado.name(), "solicitudId", solicitudId);
        try {
            AnimalDto animal = restClient.put()
                    .uri("/internal/animales/{id}/estado", animalId)
                    .headers(h -> h.setBearerAuth(tokenProvider.obtenerToken()))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(cuerpo)
                    .retrieve()
                    .body(AnimalDto.class);
            log.info("Animales confirmo el animal {} -> {} (solicitud {})", animalId, nuevoEstado, solicitudId);
            return animal;
        } catch (RestClientResponseException e) {
            throw traducir(e, animalId);
        } catch (RestClientException e) {
            log.warn("Animales no responde al cambiar el estado del animal {}: {}", animalId, e.getMessage());
            throw new ServicioNoDisponibleException("El servicio de Animales no responde", e);
        }
    }

    private <T> T ejecutarConCircuitoYReintento(Supplier<T> llamada) {
        return ejecutarConCircuito(() -> retryConsulta.executeSupplier(llamada));
    }

    private <T> T ejecutarConBulkheadYCircuito(Supplier<T> llamada) {
        try {
            return bulkhead.executeSupplier(() -> ejecutarConCircuito(llamada));
        } catch (BulkheadFullException e) {
            log.warn("Bulkhead '{}' lleno: mutacion a ms-animales rechazada rapido (503)", bulkhead.getName());
            throw new ServicioNoDisponibleException("El servicio de Animales alcanzo el limite de llamadas simultaneas", e);
        }
    }

    private <T> T ejecutarConCircuito(Supplier<T> llamada) {
        try {
            return circuitBreaker.executeSupplier(llamada);
        } catch (CallNotPermittedException e) {
            log.warn("CircuitBreaker '{}' abierto: llamada a ms-animales rechazada rapido", circuitBreaker.getName());
            throw new ServicioNoDisponibleException("El servicio de Animales no esta disponible temporalmente", e);
        }
    }

    private RuntimeException traducir(RestClientResponseException e, Long animalId) {
        HttpStatus status = HttpStatus.resolve(e.getStatusCode().value());
        if (status == HttpStatus.NOT_FOUND) {
            return new RecursoNoEncontradoException("No existe el animal " + animalId);
        }
        if (status == HttpStatus.CONFLICT) {
            return new ConflictoException(mensajeDe(e, "El animal " + animalId + " no admite ese cambio de estado"));
        }
        if (status == HttpStatus.UNAUTHORIZED || status == HttpStatus.FORBIDDEN) {
            // Problema de configuracion del cliente de servicio: no es culpa del usuario
            tokenProvider.invalidar();
            log.error("Animales rechazo el token de servicio ({}). Revisar el cliente adopciones-service en Keycloak", status);
        } else {
            log.warn("Animales respondio {} para el animal {}", e.getStatusCode(), animalId);
        }
        return new ServicioNoDisponibleException("El servicio de Animales no pudo procesar la operacion", e);
    }

    private static String mensajeDe(RestClientResponseException e, String porDefecto) {
        try {
            ErrorResponse error = e.getResponseBodyAs(ErrorResponse.class);
            return error != null && error.message() != null ? error.message() : porDefecto;
        } catch (RuntimeException ignorada) {
            return porDefecto;
        }
    }
}
