-- Bump schema_version for the download migrations (V17 config group, V18 token scope).
UPDATE teaplayer_service_meta
   SET meta_value = '15', updated_at = now()
 WHERE meta_key = 'schema_version';
