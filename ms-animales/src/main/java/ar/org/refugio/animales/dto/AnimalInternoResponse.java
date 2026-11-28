package ar.org.refugio.animales.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import ar.org.refugio.animales.model.Animal;
import ar.org.refugio.animales.model.EstadoAnimal;

/**
 * Representacion interna de un animal para consultas en lote desde ms-adopciones
 * (incluye {@code solicitudActivaId} para que el reconciliador distinga duenio de la reserva).
 */
public record AnimalInternoResponse(
        @Schema(example = "1") Long id,
        @Schema(example = "Luna") String nombre,
        @Schema(example = "DISPONIBLE") EstadoAnimal estado,
        @Schema(example = "true") boolean aptoNinios,
        @Schema(example = "true") boolean aptoOtrosAnimales,
        @Schema(example = "false") boolean requiereEspacioExterior,
        @Schema(example = "42", nullable = true) Long solicitudActivaId) {

    public static AnimalInternoResponse desde(Animal a) {
        return new AnimalInternoResponse(a.getId(), a.getNombre(), a.getEstado(),
                a.isAptoNinios(), a.isAptoOtrosAnimales(), a.isRequiereEspacioExterior(),
                a.getSolicitudActivaId());
    }
}
