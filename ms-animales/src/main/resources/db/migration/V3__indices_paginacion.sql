-- Reemplaza el indice de listado de animales por un indice compuesto que cubre
-- el filtro (estado, especie) y el ordenamiento paginado (ORDER BY id ASC LIMIT 50).
DROP INDEX IF EXISTS idx_animal_estado_especie;
CREATE INDEX idx_animal_estado_especie_id ON animal (estado, especie, id);
