-- Allow the download scope for API tokens used by remote download clients.
ALTER TABLE teaplayer_api_token DROP CONSTRAINT IF EXISTS ck_api_token__scopes;
ALTER TABLE teaplayer_api_token
  ADD CONSTRAINT ck_api_token__scopes CHECK (
    scopes <@ ARRAY['read','admin','download']::text[] AND array_length(scopes, 1) >= 1
  );
