-- Provisions the database for local runs. In other environments the platform provides the database, and the
-- application only needs a login which is member of the role given to the migrate admin process.
--
-- This part runs on master, and creates the logins and the database. init-database.sql then sets up the database,
-- connected to it, as the local server is an Azure SQL Database, where USE can't switch to another database. Both can
-- be run again.
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'hello_world')
    CREATE LOGIN [hello_world] WITH PASSWORD = '$(HELLO_WORLD_PASSWORD)'
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'hello_world_backoffice')
    CREATE LOGIN [hello_world_backoffice] WITH PASSWORD = '$(HELLO_WORLD_BACKOFFICE_PASSWORD)'
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'hello_world_mcp')
    CREATE LOGIN [hello_world_mcp] WITH PASSWORD = '$(HELLO_WORLD_MCP_PASSWORD)'
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'hello_world_admin')
    CREATE LOGIN [hello_world_admin] WITH PASSWORD = '$(HELLO_WORLD_ADMIN_PASSWORD)'
GO
-- CREATE DATABASE must be the only statement of its batch in Azure SQL Database, which EXEC gives it
IF DB_ID('hello_world') IS NULL
    EXEC ('CREATE DATABASE [hello_world] COLLATE Norwegian_100_CS_AS_SC_UTF8')
GO
