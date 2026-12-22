CREATE USER 'monitor'@'%' IDENTIFIED BY 'monitor';
GRANT SELECT ON performance_schema.events_statements_summary_by_digest TO 'monitor'@'%';
GRANT SELECT ON performance_schema.global_status TO 'monitor'@'%';
