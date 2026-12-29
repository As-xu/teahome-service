-- 远程下载：记录提交时客户端带入的播放请求头（Referer/Origin/User-Agent），供 worker 抓取清单与分片时使用。
ALTER TABLE teaplayer_download_job ADD COLUMN IF NOT EXISTS request_headers TEXT;

UPDATE teaplayer_service_meta
   SET meta_value = '16', updated_at = now()
 WHERE meta_key = 'schema_version';
