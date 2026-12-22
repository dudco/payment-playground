CREATE EXTENSION pg_stat_statements;
CREATE ROLE monitor LOGIN PASSWORD 'monitor';
GRANT pg_read_all_stats TO monitor;
