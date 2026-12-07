-- Two completed batches of chunk 0 followed by one of chunk 1, all in job 42.

INSERT INTO batch(name,status) VALUES ('15-870970:1-42-0-1', 'COMPLETED');
INSERT INTO batch(name,status) VALUES ('15-870970:2-42-0-2', 'COMPLETED');
INSERT INTO batch(name,status) VALUES ('15-870970:3-42-1-0', 'COMPLETED');

INSERT INTO staged_item(batch,sink_id,record_key,job_id,chunk_id,item_id) VALUES (1, 15, '870970:1', 42, 0, 1);
INSERT INTO staged_item(batch,sink_id,record_key,job_id,chunk_id,item_id) VALUES (2, 15, '870970:2', 42, 0, 2);
INSERT INTO staged_item(batch,sink_id,record_key,job_id,chunk_id,item_id) VALUES (3, 15, '870970:3', 42, 1, 0);
