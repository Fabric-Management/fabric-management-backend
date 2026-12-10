ALTER TABLE production.prod_fabric_yarn
    ADD COLUMN kg_per_finished_metre numeric(10, 6),
    ADD CONSTRAINT ck_prod_fabric_yarn_consumption_positive
        CHECK (kg_per_finished_metre > 0);
