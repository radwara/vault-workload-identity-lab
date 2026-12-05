\getenv app_password DB_PASSWORD
CREATE ROLE project_app LOGIN PASSWORD :'app_password';

CREATE TABLE projects (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name varchar(120) NOT NULL
);

GRANT SELECT, INSERT ON projects TO project_app;
GRANT USAGE ON SEQUENCE projects_id_seq TO project_app;
