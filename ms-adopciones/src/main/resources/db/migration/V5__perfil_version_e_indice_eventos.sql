-- Bloqueo optimista en Perfil (@Version) e indice sobre evento_solicitud(fecha)
-- para acotar la ventana temporal de ReconciliadorAdopciones (findRecientesPorEstados).
ALTER TABLE perfil ADD COLUMN version BIGINT NOT NULL DEFAULT 0;

CREATE INDEX idx_evento_solicitud_fecha ON evento_solicitud (fecha);
