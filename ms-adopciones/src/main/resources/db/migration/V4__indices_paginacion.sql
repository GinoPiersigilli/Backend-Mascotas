-- Reemplaza el indice de listado por adoptante por un indice compuesto que cubre
-- el filtro adoptante_id y el ordenamiento paginado (ORDER BY id DESC LIMIT 50).
DROP INDEX IF EXISTS idx_solicitud_adoptante_id;
CREATE INDEX idx_solicitud_adoptante_id_desc ON solicitud (adoptante_id, id DESC);
