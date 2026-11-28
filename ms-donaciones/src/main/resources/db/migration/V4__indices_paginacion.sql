-- Reemplaza el indice de listado por donante por un indice compuesto que cubre
-- el filtro donante_id y el ordenamiento paginado (ORDER BY id DESC LIMIT 50).
DROP INDEX IF EXISTS idx_donacion_donante_id;
CREATE INDEX idx_donacion_donante_id_desc ON donacion (donante_id, id DESC);
