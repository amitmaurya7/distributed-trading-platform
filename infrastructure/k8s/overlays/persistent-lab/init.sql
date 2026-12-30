\getenv app_password DB_PASSWORD
SET log_statement = 'none';
SET log_min_error_statement = 'panic';
CREATE ROLE dtp LOGIN PASSWORD :'app_password';
ALTER DATABASE dtp OWNER TO dtp;
