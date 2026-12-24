-- Remote download jobs: server-side HLS download and MP4 handoff to clients.
CREATE TABLE teaplayer_download_job (
    id                  uuid        PRIMARY KEY,
    token_id            bigint      NOT NULL REFERENCES teaplayer_api_token(id) ON DELETE CASCADE,
    client_job_id       varchar(128) NOT NULL,
    request_hash        char(64)    NOT NULL,
    playlist_url        text        NOT NULL,
    playlist_hash       char(64)    NOT NULL,
    source_host         varchar(255) NOT NULL DEFAULT '',
    title               varchar(200) NOT NULL,
    line_name           varchar(80)  NOT NULL DEFAULT '',
    episode_name        varchar(120) NOT NULL DEFAULT '',
    source_id           varchar(120) NOT NULL DEFAULT '',
    item_id             varchar(120) NOT NULL DEFAULT '',
    cover_url           text,
    status              varchar(16) NOT NULL,
    delete_requested_at timestamptz,
    cleanup_pending     boolean     NOT NULL DEFAULT false,
    server_paused       boolean     NOT NULL DEFAULT false,
    pause_reason        varchar(32),
    segments_total      integer     NOT NULL DEFAULT 0,
    segments_done       integer     NOT NULL DEFAULT 0,
    bytes_downloaded    bigint      NOT NULL DEFAULT 0,
    bytes_total         bigint      NOT NULL DEFAULT 0,
    reserved_bytes      bigint      NOT NULL DEFAULT 0,
    file_name           varchar(255) NOT NULL DEFAULT '',
    output_file         varchar(80) NOT NULL DEFAULT '',
    file_size           bigint      NOT NULL DEFAULT 0,
    duration_ms         bigint      NOT NULL DEFAULT 0,
    sha256              char(64)    NOT NULL DEFAULT '',
    error_code          varchar(48),
    error_message       text,
    retryable           boolean     NOT NULL DEFAULT false,
    retry_count         integer     NOT NULL DEFAULT 0,
    recover_count       integer     NOT NULL DEFAULT 0,
    lease_owner         varchar(64),
    lease_until         timestamptz,
    lease_epoch         bigint      NOT NULL DEFAULT 0,
    last_progress_at    timestamptz,
    worker_id           varchar(64),
    created_at          timestamptz NOT NULL DEFAULT now(),
    updated_at          timestamptz NOT NULL DEFAULT now(),
    started_at          timestamptz,
    finished_at         timestamptz,
    expires_at          timestamptz,
    acknowledged_at     timestamptz,
    CONSTRAINT ck_dl_status CHECK (status IN
        ('queued','resolving','downloading','merging','ready','failed','canceled','expired','deleting')),
    CONSTRAINT ck_dl_sizes CHECK (file_size >= 0 AND bytes_downloaded >= 0
        AND segments_done >= 0 AND segments_total >= 0 AND reserved_bytes >= 0),
    CONSTRAINT ck_dl_title CHECK (char_length(title) BETWEEN 1 AND 200)
);

CREATE INDEX ix_dl_token_updated
    ON teaplayer_download_job (token_id, updated_at DESC);
CREATE INDEX ix_dl_worker_claim
    ON teaplayer_download_job (status, created_at)
    WHERE status = 'queued';
CREATE INDEX ix_dl_lease_expiry
    ON teaplayer_download_job (lease_until)
    WHERE status IN ('resolving','downloading','merging');
CREATE INDEX ix_dl_token_status
    ON teaplayer_download_job (token_id, status, created_at);
CREATE INDEX ix_dl_expiry
    ON teaplayer_download_job (expires_at)
    WHERE expires_at IS NOT NULL;
CREATE INDEX ix_dl_deleting
    ON teaplayer_download_job (delete_requested_at)
    WHERE status = 'deleting';
CREATE UNIQUE INDEX uq_dl_token_client_active
    ON teaplayer_download_job (token_id, client_job_id)
    WHERE status <> 'deleting';

COMMENT ON TABLE teaplayer_download_job IS '服务端远程下载任务；status=deleting 为删除墓碑';

UPDATE teaplayer_service_meta
   SET meta_value = '14', updated_at = now()
 WHERE meta_key = 'schema_version';
