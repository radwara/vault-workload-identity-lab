DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'project_access') THEN
        CREATE ROLE project_access NOLOGIN;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'vault_issuer') THEN
        CREATE ROLE vault_issuer LOGIN CREATEROLE;
    END IF;
END
$$;

ALTER ROLE vault_issuer PASSWORD :'issuer_password';
GRANT SELECT, INSERT ON projects TO project_access;
GRANT USAGE ON SEQUENCE projects_id_seq TO project_access;
GRANT project_access TO vault_issuer WITH ADMIN OPTION;
