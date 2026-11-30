-- Provisions the database for local runs. In other environments the platform provides the database, and the
-- application only needs a login which is member of the role given to the migrate admin process.
IF NOT EXISTS (SELECT 1 FROM sys.server_principals WHERE name = 'chess_analysis')
    CREATE LOGIN [chess_analysis] WITH PASSWORD = '$(CHESS_ANALYSIS_PASSWORD)'
IF DB_ID('chess_analysis') IS NULL
    CREATE DATABASE [chess_analysis] COLLATE Norwegian_100_CS_AS_SC_UTF8
GO
USE [chess_analysis]
IF DATABASE_PRINCIPAL_ID('chess_analysis') IS NULL
    CREATE USER [chess_analysis] FOR LOGIN [chess_analysis]
IF DATABASE_PRINCIPAL_ID('ChessAnalysis') IS NULL
    CREATE ROLE [ChessAnalysis]
ALTER ROLE [ChessAnalysis] ADD MEMBER [chess_analysis]
GO
