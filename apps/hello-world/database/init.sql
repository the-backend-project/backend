-- Provisions the database for local runs. In other environments the platform provides the database, and the
-- application only needs a login which is member of the role given to the migrate admin process.
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'hello_world')
    CREATE LOGIN [hello_world] WITH PASSWORD = '$(HELLO_WORLD_PASSWORD)'
IF DB_ID('hello_world') IS NULL
    CREATE DATABASE [hello_world] COLLATE Norwegian_100_CS_AS_SC_UTF8
GO
USE [hello_world]
IF DATABASE_PRINCIPAL_ID('hello_world') IS NULL
    CREATE USER [hello_world] FOR LOGIN [hello_world]
IF DATABASE_PRINCIPAL_ID('HelloWorld') IS NULL
    CREATE ROLE [HelloWorld]
ALTER ROLE [HelloWorld] ADD MEMBER [hello_world]
GO
-- The backoffice of the application, which has a schema of its own and may only read that of the application, as its
-- migrate admin process grants its role
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'hello_world_backoffice')
    CREATE LOGIN [hello_world_backoffice] WITH PASSWORD = '$(HELLO_WORLD_BACKOFFICE_PASSWORD)'
GO
USE [hello_world]
IF DATABASE_PRINCIPAL_ID('hello_world_backoffice') IS NULL
    CREATE USER [hello_world_backoffice] FOR LOGIN [hello_world_backoffice]
IF DATABASE_PRINCIPAL_ID('HelloWorldBackoffice') IS NULL
    CREATE ROLE [HelloWorldBackoffice]
ALTER ROLE [HelloWorldBackoffice] ADD MEMBER [hello_world_backoffice]
GO
-- The migrate admin processes, which create the schemas and their tables, and grant the roles access to them. They own
-- what they create, which lets them grant it, and need no other rights. On Azure the migrate admin process runs as the
-- server administrator instead (see docs/azure-functions.md and issue #412).
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'hello_world_admin')
    CREATE LOGIN [hello_world_admin] WITH PASSWORD = '$(HELLO_WORLD_ADMIN_PASSWORD)'
GO
USE [hello_world]
IF DATABASE_PRINCIPAL_ID('hello_world_admin') IS NULL
    CREATE USER [hello_world_admin] FOR LOGIN [hello_world_admin]
GRANT CREATE SCHEMA, CREATE TABLE TO [hello_world_admin]
GO
