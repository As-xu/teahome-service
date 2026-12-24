-- Allow the download configuration group in existing databases.
ALTER TABLE teaplayer_config_def DROP CONSTRAINT IF EXISTS ck_config_def__group;
ALTER TABLE teaplayer_config_def
  ADD CONSTRAINT ck_config_def__group CHECK (group_name IN
    ('retention', 'crawl', 'http', 'search', 'feed', 'image', 'admin', 'logging', 'metrics', 'system', 'download'));
