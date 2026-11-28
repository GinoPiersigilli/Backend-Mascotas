package ar.org.refugio.adopciones.config;

import jakarta.validation.constraints.NotNull;
import org.hibernate.validator.constraints.time.DurationMin;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;

/** Ventanas temporales configurables del reconciliador de estados con ms-animales (ADR-30). */
@Validated
@ConfigurationProperties("adopciones.reconciliacion")
public record ReconciliacionProperties(
        @NotNull @DurationMin(minutes = 1) Duration ventanaTerminales,
        @NotNull @DurationMin(days = 1) Duration ventanaFinalizadas) {

    public static final Duration VENTANA_TERMINALES_POR_DEFECTO = Duration.ofDays(7);
    public static final Duration VENTANA_FINALIZADAS_POR_DEFECTO = Duration.ofDays(30);

    public ReconciliacionProperties {
        ventanaTerminales = ventanaTerminales == null ? VENTANA_TERMINALES_POR_DEFECTO : ventanaTerminales;
        ventanaFinalizadas = ventanaFinalizadas == null ? VENTANA_FINALIZADAS_POR_DEFECTO : ventanaFinalizadas;
    }
}
