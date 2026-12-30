\getenv app_password DB_PASSWORD
\getenv migration_password SPRING_FLYWAY_PASSWORD
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
CREATE ROLE dtp LOGIN PASSWORD :'migration_password';
CREATE ROLE dtp_app LOGIN PASSWORD :'app_password';
ALTER DATABASE dtp OWNER TO dtp;
REVOKE ALL ON DATABASE dtp FROM PUBLIC;
GRANT CONNECT ON DATABASE dtp TO dtp_app;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
