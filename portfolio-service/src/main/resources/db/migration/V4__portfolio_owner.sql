-- Existing ownerless rows cannot be assigned safely; the migration requires a clean portfolio table.
ALTER TABLE portfolio
    ADD COLUMN owner_id BIGINT NOT NULL CONSTRAINT portfolio_owner_fk REFERENCES users (id);

CREATE INDEX portfolio_owner_id_id_idx ON portfolio (owner_id, id);
