-- Старые выплаты и переводы заказчиков остаются в TRON без дополнительного сбора.
-- Колонка tron_address хранит адрес назначения в сети, зафиксированной в заявке.
ALTER TABLE transfer
    ADD COLUMN network VARCHAR(8) NOT NULL DEFAULT 'TRC20' CHECK (network IN ('TRC20', 'BEP20', 'TON')),
    ADD COLUMN network_fee_kopecks BIGINT NOT NULL DEFAULT 0 CHECK (network_fee_kopecks >= 0);
