-- Permite reservar una donacion PENDIENTE por (donante_id, idempotency_key) antes de llamar
-- a Mercado Pago, evitando crear dos preferencias de pago ante doble clic concurrente (ADR-29).
ALTER TABLE donacion
    ALTER COLUMN link_pago DROP NOT NULL;
