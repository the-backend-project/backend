-- The users, roles and rights in the database hello_world, run connected to it once init-server.sql has
-- created it and the logins
IF DATABASE_PRINCIPAL_ID('hello_world') IS NULL
    CREATE USER [hello_world] FOR LOGIN [hello_world]
IF DATABASE_PRINCIPAL_ID('HelloWorld') IS NULL
    CREATE ROLE [HelloWorld]
ALTER ROLE [HelloWorld] ADD MEMBER [hello_world]
GO
-- The backoffice of the application, which has a schema of its own and may only read that of the application, as its
-- migrate admin process grants its role
IF DATABASE_PRINCIPAL_ID('hello_world_backoffice') IS NULL
    CREATE USER [hello_world_backoffice] FOR LOGIN [hello_world_backoffice]
IF DATABASE_PRINCIPAL_ID('HelloWorldBackoffice') IS NULL
    CREATE ROLE [HelloWorldBackoffice]
ALTER ROLE [HelloWorldBackoffice] ADD MEMBER [hello_world_backoffice]
GO
-- The MCP server of the application, which has a schema of its own and none of the application's, as it calls the
-- application's API
IF DATABASE_PRINCIPAL_ID('hello_world_mcp') IS NULL
    CREATE USER [hello_world_mcp] FOR LOGIN [hello_world_mcp]
IF DATABASE_PRINCIPAL_ID('HelloWorldMcp') IS NULL
    CREATE ROLE [HelloWorldMcp]
ALTER ROLE [HelloWorldMcp] ADD MEMBER [hello_world_mcp]
GO
-- The migrate admin processes, which create the schemas and their tables, and grant the roles access to them. They own
-- what they create, which lets them grant it, and need no other rights. The deployment to Azure gives the migrate
-- admin process the same rights (see docs/azure-functions.md).
IF DATABASE_PRINCIPAL_ID('hello_world_admin') IS NULL
    CREATE USER [hello_world_admin] FOR LOGIN [hello_world_admin]
GRANT CREATE SCHEMA, CREATE TABLE TO [hello_world_admin]
GO
