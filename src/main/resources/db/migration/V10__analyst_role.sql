-- V10__analyst_role.sql
-- Phase 5D-LC: Allow ANALYST role in users table

ALTER TABLE users DROP CONSTRAINT IF EXISTS users_role_check;
ALTER TABLE users ADD CONSTRAINT users_role_check CHECK (role IN ('CUSTOMER', 'ANALYST', 'ADMIN'));
