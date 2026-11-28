package ar.org.refugio.adopciones.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ar.org.refugio.adopciones.client.AnimalDto;
import ar.org.refugio.adopciones.client.AnimalesClient;
import ar.org.refugio.adopciones.client.EstadoAnimal;
import ar.org.refugio.adopciones.config.ReconciliacionProperties;
import ar.org.refugio.adopciones.dto.ReconciliacionResponse;
import ar.org.refugio.adopciones.dto.ReconciliacionResponse.DetalleInconsistencia;
import ar.org.refugio.adopciones.model.EstadoSolicitud;
import ar.org.refugio.adopciones.model.Solicitud;
import ar.org.refugio.adopciones.repository.SolicitudRepository;
import ar.org.refugio.common.exception.ConflictoException;
import ar.org.refugio.common.exception.ServicioNoDisponibleException;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Reconciliador de estados entre ms-adopciones y ms-animales (F3 / ADR-06 / ADR-30).
 *
 * Detecta y repara de forma idempotente las inconsistencias residuales tipicas de ADR-06
 * (incluyendo solicitudes CANCELADA, RECHAZADA o REVERTIDA recientes cuyo animal quedo
 * asociado a esa solicitud). Consulta los animales en lote ({@code GET /internal/animales?ids=...})
 * para evitar N llamadas HTTP por corrida.
 */
@Service
public class ReconciliadorAdopciones {

    private static final Logger log = LoggerFactory.getLogger(ReconciliadorAdopciones.class);
    private static final Set<EstadoSolicitud> ESTADOS_TERMINALES_LIBERABLES = EnumSet.of(
            EstadoSolicitud.CANCELADA, EstadoSolicitud.RECHAZADA, EstadoSolicitud.REVERTIDA);

    private final SolicitudRepository solicitudRepository;
    private final AnimalesClient animalesClient;
    private final TransactionTemplate txReadOnly;
    private final Clock clock;
    private final ReconciliacionProperties props;
    private final Counter reparadasCounter;
    private final Counter conflictosCounter;

    public ReconciliadorAdopciones(SolicitudRepository solicitudRepository, AnimalesClient animalesClient,
                                   PlatformTransactionManager transactionManager, Clock clock,
                                   ReconciliacionProperties props, MeterRegistry meterRegistry) {
        this.solicitudRepository = solicitudRepository;
        this.animalesClient = animalesClient;
        this.txReadOnly = new TransactionTemplate(transactionManager);
        this.txReadOnly.setReadOnly(true);
        this.clock = clock;
        this.props = props;
        this.reparadasCounter = Counter.builder("adopciones.reconciliacion.reparadas")
                .description("Total de inconsistencias Solicitud/Animal reparadas automaticamente (ADR-06)")
                .register(meterRegistry);
        this.conflictosCounter = Counter.builder("adopciones.reconciliacion.conflictos")
                .description("Total de inconsistencias Solicitud/Animal que requieren revision manual (ADR-06)")
                .register(meterRegistry);
    }

    public ReconciliacionResponse reconciliar() {
        List<Candidata> candidatas = txReadOnly.execute(st -> cargarCandidatas());
        if (candidatas == null || candidatas.isEmpty()) {
            return new ReconciliacionResponse(0, 0, 0, 0, List.of());
        }

        animalesClient.asegurarToken();
        List<Long> animalIds = candidatas.stream().map(Candidata::animalId).distinct().toList();
        final Map<Long, AnimalDto> animalesPorId;
        try {
            animalesPorId = animalesClient.obtenerVarios(animalIds);
        } catch (ServicioNoDisponibleException e) {
            List<DetalleInconsistencia> errores = candidatas.stream()
                    .map(c -> new DetalleInconsistencia(c.solicitudId(), c.animalId(), c.estado(),
                            null, estadoEsperado(c.estado()), "ERROR_REMOTO", e.getMessage()))
                    .toList();
            log.warn("Reconciliacion: no se pudo consultar el lote de {} animales: {}", animalIds.size(), e.getMessage());
            return new ReconciliacionResponse(candidatas.size(), 0, 0, candidatas.size(), errores);
        }

        int reparadas = 0;
        int conflictos = 0;
        int erroresRemotos = 0;
        List<DetalleInconsistencia> detalles = new ArrayList<>();

        for (Candidata c : candidatas) {
            EstadoAnimal esperado = estadoEsperado(c.estado());
            AnimalDto animal = animalesPorId.get(c.animalId());
            if (animal == null) {
                erroresRemotos++;
                detalles.add(new DetalleInconsistencia(c.solicitudId(), c.animalId(), c.estado(),
                        null, esperado, "ERROR_REMOTO", "No existe el animal " + c.animalId()));
                log.warn("Reconciliacion: animal {} no encontrado para solicitud {}", c.animalId(), c.solicitudId());
                continue;
            }

            if (animal.estado() == esperado) {
                continue;
            }

            if (ESTADOS_TERMINALES_LIBERABLES.contains(c.estado())) {
                if (!debeLiberarsePorTerminal(animal, c.solicitudId())) {
                    continue;
                }
            }

            if (esAutoReparable(c.estado(), animal, c.solicitudId())) {
                try {
                    animalesClient.cambiarEstado(c.animalId(), esperado, c.solicitudId());
                    reparadas++;
                    reparadasCounter.increment();
                    String detalle = "Estado del animal reparado de " + animal.estado() + " a " + esperado;
                    detalles.add(new DetalleInconsistencia(c.solicitudId(), c.animalId(), c.estado(),
                            animal.estado(), esperado, "REPARADA", detalle));
                    log.warn("Reconciliacion ADR-06 REPARADA: solicitud={} ({}) animal={} {} -> {}",
                            c.solicitudId(), c.estado(), c.animalId(), animal.estado(), esperado);
                } catch (ConflictoException e) {
                    conflictos++;
                    conflictosCounter.increment();
                    detalles.add(new DetalleInconsistencia(c.solicitudId(), c.animalId(), c.estado(),
                            animal.estado(), esperado, "CONFLICTO", e.getMessage()));
                    log.warn("Reconciliacion ADR-06 CONFLICTO al reparar solicitud={} animal={}: {}",
                            c.solicitudId(), c.animalId(), e.getMessage());
                } catch (ServicioNoDisponibleException e) {
                    erroresRemotos++;
                    detalles.add(new DetalleInconsistencia(c.solicitudId(), c.animalId(), c.estado(),
                            animal.estado(), esperado, "ERROR_REMOTO", e.getMessage()));
                    log.warn("Reconciliacion ADR-06 ERROR_REMOTO al reparar solicitud={} animal={}: {}",
                            c.solicitudId(), c.animalId(), e.getMessage());
                }
            } else {
                conflictos++;
                conflictosCounter.increment();
                String detalle = "Desincronizacion no auto-reparable (requiere revision manual): solicitud "
                        + c.estado() + " con animal en " + animal.estado();
                detalles.add(new DetalleInconsistencia(c.solicitudId(), c.animalId(), c.estado(),
                        animal.estado(), esperado, "CONFLICTO", detalle));
                log.warn("Reconciliacion ADR-06 CONFLICTO: solicitud={} ({}) animal={} detectado={} esperado={}",
                        c.solicitudId(), c.estado(), c.animalId(), animal.estado(), esperado);
            }
        }

        return new ReconciliacionResponse(candidatas.size(), reparadas, conflictos, erroresRemotos, List.copyOf(detalles));
    }

    private List<Candidata> cargarCandidatas() {
        List<Solicitud> activas = solicitudRepository.findByEstadoInOrderByIdAsc(EstadoSolicitud.activas());
        Set<Long> animalesConProcesoAvanzado = activas.stream()
                .filter(s -> s.getEstado() == EstadoSolicitud.APROBADA || s.getEstado() == EstadoSolicitud.EN_ADAPTACION)
                .map(Solicitud::getAnimalId)
                .collect(Collectors.toSet());
        Set<Long> animalesCubiertos = activas.stream().map(Solicitud::getAnimalId).collect(Collectors.toSet());

        List<Candidata> resultado = new ArrayList<>();
        for (Solicitud s : activas) {
            if (s.getEstado() == EstadoSolicitud.PENDIENTE && animalesConProcesoAvanzado.contains(s.getAnimalId())) {
                continue;
            }
            resultado.add(new Candidata(s.getId(), s.getAnimalId(), s.getEstado()));
        }

        LocalDateTime ahora = LocalDateTime.now(clock);
        LocalDateTime desdeFinalizadas = ahora.minus(props.ventanaFinalizadas());
        for (Solicitud s : solicitudRepository.findByEstadoAndFechaControlAfterOrderByIdAsc(
                EstadoSolicitud.FINALIZADA, desdeFinalizadas)) {
            if (animalesCubiertos.add(s.getAnimalId())) {
                resultado.add(new Candidata(s.getId(), s.getAnimalId(), s.getEstado()));
            }
        }

        LocalDateTime desdeTerminales = ahora.minus(props.ventanaTerminales());
        for (Solicitud s : solicitudRepository.findRecientesPorEstados(ESTADOS_TERMINALES_LIBERABLES, desdeTerminales)) {
            if (!animalesCubiertos.contains(s.getAnimalId())) {
                resultado.add(new Candidata(s.getId(), s.getAnimalId(), s.getEstado()));
            }
        }
        return resultado;
    }

    private static boolean debeLiberarsePorTerminal(AnimalDto animal, Long solicitudId) {
        boolean enCurso = animal.estado() == EstadoAnimal.RESERVADO || animal.estado() == EstadoAnimal.EN_ADAPTACION;
        return enCurso && Objects.equals(animal.solicitudActivaId(), solicitudId);
    }

    private static EstadoAnimal estadoEsperado(EstadoSolicitud estadoSolicitud) {
        return switch (estadoSolicitud) {
            case PENDIENTE, CANCELADA, RECHAZADA, REVERTIDA -> EstadoAnimal.DISPONIBLE;
            case APROBADA -> EstadoAnimal.RESERVADO;
            case EN_ADAPTACION -> EstadoAnimal.EN_ADAPTACION;
            case FINALIZADA -> EstadoAnimal.ADOPTADO;
        };
    }

    private static boolean esAutoReparable(EstadoSolicitud estadoSolicitud, AnimalDto animal, Long solicitudId) {
        return switch (estadoSolicitud) {
            case PENDIENTE -> animal.estado() == EstadoAnimal.RESERVADO;
            case APROBADA -> animal.estado() == EstadoAnimal.DISPONIBLE;
            case EN_ADAPTACION -> animal.estado() == EstadoAnimal.RESERVADO;
            case FINALIZADA -> animal.estado() == EstadoAnimal.EN_ADAPTACION;
            case CANCELADA, RECHAZADA, REVERTIDA -> debeLiberarsePorTerminal(animal, solicitudId);
        };
    }

    private record Candidata(Long solicitudId, Long animalId, EstadoSolicitud estado) {
    }
}
