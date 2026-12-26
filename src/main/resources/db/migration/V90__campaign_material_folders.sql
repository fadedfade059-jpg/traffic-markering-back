-- NULL is the original campaign-wide folder. Existing material rows remain untouched.
alter table brand_character add constraint uq_brand_character_campaign_id unique (campaign_id, id);
alter table campaign_material add column character_id uuid,
    add constraint fk_campaign_material_folder foreign key (campaign_id, character_id)
        references brand_character (campaign_id, id);
