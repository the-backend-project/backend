CREATE LOGIN [testlogin] WITH PASSWORD='Please_hide_me!'
CREATE LOGIN [testadmin] WITH PASSWORD='Please_hide_me_too!'
CREATE DATABASE [work] COLLATE Norwegian_100_CS_AS_SC_UTF8
GO
USE [work]
CREATE USER [testuser] FOR LOGIN [testlogin]
CREATE ROLE [Test];
ALTER ROLE [Test] ADD MEMBER [testuser];
CREATE USER [testadmin] FOR LOGIN [testadmin]
ALTER ROLE [db_owner] ADD MEMBER [testadmin];
