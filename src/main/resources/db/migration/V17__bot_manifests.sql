-- The declaration belongs to the registered identity and survives token rotation.
ALTER TABLE bots
    ADD COLUMN manifest jsonb,
    ADD COLUMN manifest_revision uuid,
    ADD CONSTRAINT bots_manifest_revision_check CHECK ((manifest IS NULL) = (manifest_revision IS NULL));
