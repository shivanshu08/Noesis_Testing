-- ============================================================
-- Noesis Testing Platform - PostgreSQL Database Schema
-- ============================================================

-- Run: psql -U postgres -f schema.sql
-- Or: CREATE DATABASE noesis_testing; \c noesis_testing; \i schema.sql

-- Custom ENUM types
DO $$ BEGIN
    CREATE TYPE user_role AS ENUM ('admin', 'tester', 'viewer');
EXCEPTION WHEN duplicate_object THEN NULL;
END $$;

DO $$ BEGIN
    CREATE TYPE run_type AS ENUM ('single', 'suite', 'custom');
EXCEPTION WHEN duplicate_object THEN NULL;
END $$;

DO $$ BEGIN
    CREATE TYPE run_status AS ENUM ('queued', 'running', 'paused', 'passed', 'failed', 'error', 'stopped');
EXCEPTION WHEN duplicate_object THEN NULL;
END $$;

DO $$ BEGIN
    CREATE TYPE result_status AS ENUM ('queued', 'running', 'paused', 'passed', 'failed', 'error', 'skipped');
EXCEPTION WHEN duplicate_object THEN NULL;
END $$;

DO $$ BEGIN
    CREATE TYPE log_level AS ENUM ('INFO', 'WARN', 'ERROR', 'DEBUG');
EXCEPTION WHEN duplicate_object THEN NULL;
END $$;

-- ============================================================
-- Users & Authentication
-- ============================================================
CREATE TABLE IF NOT EXISTS users (
    id SERIAL PRIMARY KEY,
    username VARCHAR(50) NOT NULL UNIQUE,
    email VARCHAR(100) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    full_name VARCHAR(100) NOT NULL,
    role user_role NOT NULL DEFAULT 'tester',
    avatar_url VARCHAR(255) DEFAULT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    failed_login_attempts INT NOT NULL DEFAULT 0,
    is_locked BOOLEAN NOT NULL DEFAULT FALSE,
    locked_at TIMESTAMP DEFAULT NULL,
    locked_by INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    unlocked_at TIMESTAMP DEFAULT NULL,
    unlocked_by INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    platform_access TEXT[] NOT NULL DEFAULT ARRAY['test-automation']::TEXT[],
    last_login TIMESTAMP DEFAULT NULL,
    run_count INT NOT NULL DEFAULT 0,
    suites_created INT NOT NULL DEFAULT 0,
    scripts_registered INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_users_username ON users(username);
CREATE INDEX IF NOT EXISTS idx_users_email ON users(email);

-- Auto-update updated_at trigger
CREATE OR REPLACE FUNCTION update_updated_at_column()
RETURNS TRIGGER AS $$
BEGIN
    NEW.updated_at = CURRENT_TIMESTAMP;
    RETURN NEW;
END;
$$ language 'plpgsql';

DROP TRIGGER IF EXISTS update_users_updated_at ON users;
CREATE TRIGGER update_users_updated_at BEFORE UPDATE ON users
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- ============================================================
-- Script Categories
-- ============================================================
CREATE TABLE IF NOT EXISTS script_categories (
    id SERIAL PRIMARY KEY,
    name VARCHAR(100) NOT NULL UNIQUE,
    description TEXT DEFAULT NULL,
    icon VARCHAR(50) DEFAULT 'pi-folder',
    color VARCHAR(20) DEFAULT '#6366f1',
    sort_order INT NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- ============================================================
-- ST Scripts Registry
-- ============================================================
CREATE TABLE IF NOT EXISTS scripts (
    id SERIAL PRIMARY KEY,
    name VARCHAR(200) NOT NULL,
    class_name VARCHAR(300) NOT NULL UNIQUE,
    method_name VARCHAR(200) DEFAULT NULL,
    category_id INT NOT NULL REFERENCES script_categories(id) ON DELETE RESTRICT,
    description TEXT DEFAULT NULL,
    file_path VARCHAR(500) NOT NULL,
    config_file VARCHAR(200) DEFAULT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    tags JSONB DEFAULT NULL,
    created_by INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_scripts_category ON scripts(category_id);
CREATE INDEX IF NOT EXISTS idx_scripts_class_name ON scripts(class_name);
CREATE INDEX IF NOT EXISTS idx_scripts_active ON scripts(is_active);

DROP TRIGGER IF EXISTS update_scripts_updated_at ON scripts;
CREATE TRIGGER update_scripts_updated_at BEFORE UPDATE ON scripts
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- ============================================================
-- Script Dependency Graph (script -> prerequisite script)
-- ============================================================
CREATE TABLE IF NOT EXISTS script_dependencies (
    id BIGSERIAL PRIMARY KEY,
    script_id INT NOT NULL REFERENCES scripts(id) ON DELETE CASCADE,
    depends_on_script_id INT NOT NULL REFERENCES scripts(id) ON DELETE CASCADE,
    created_by INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT script_dependencies_no_self_dependency CHECK (script_id <> depends_on_script_id),
    UNIQUE (script_id, depends_on_script_id)
);

CREATE INDEX IF NOT EXISTS idx_script_dependencies_script ON script_dependencies(script_id);
DO $$ BEGIN
    IF EXISTS (SELECT 1 FROM information_schema.columns WHERE table_schema=current_schema()
        AND table_name='script_dependencies' AND column_name='depends_on_script_id') THEN
        ALTER TABLE script_dependencies RENAME COLUMN depends_on_script_id TO dependency_script_id;
    END IF;
END $$;
CREATE INDEX IF NOT EXISTS idx_script_dependencies_depends_on ON script_dependencies(dependency_script_id);

-- ============================================================
-- Script Configuration Resource Snapshot
-- ============================================================
CREATE TABLE IF NOT EXISTS script_configuration_resources (
    id BIGSERIAL PRIMARY KEY,
    script_id INT NOT NULL REFERENCES scripts(id) ON DELETE CASCADE,
    resource_type VARCHAR(40) NOT NULL,
    reference_value VARCHAR(1000) NOT NULL,
    resolved_path VARCHAR(1200) DEFAULT NULL,
    exists_on_disk BOOLEAN NOT NULL DEFAULT FALSE,
    source_kind VARCHAR(40) NOT NULL DEFAULT 'parser',
    metadata JSONB DEFAULT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (script_id, resource_type, reference_value)
);

CREATE INDEX IF NOT EXISTS idx_script_config_resources_script ON script_configuration_resources(script_id);
CREATE INDEX IF NOT EXISTS idx_script_config_resources_type ON script_configuration_resources(resource_type);
CREATE INDEX IF NOT EXISTS idx_script_config_resources_exists ON script_configuration_resources(exists_on_disk);

DROP TRIGGER IF EXISTS update_script_configuration_resources_updated_at ON script_configuration_resources;
CREATE TRIGGER update_script_configuration_resources_updated_at BEFORE UPDATE ON script_configuration_resources
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- ============================================================
-- Script Configuration File Change Audit
-- ============================================================
CREATE TABLE IF NOT EXISTS script_configuration_change_logs (
    id BIGSERIAL PRIMARY KEY,
    script_id INT NOT NULL REFERENCES scripts(id) ON DELETE CASCADE,
    file_path VARCHAR(1400) NOT NULL,
    file_type VARCHAR(40) NOT NULL,
    previous_content TEXT DEFAULT NULL,
    updated_content TEXT DEFAULT NULL,
    change_summary JSONB DEFAULT NULL,
    changed_by INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    changed_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_script_config_change_logs_script_time ON script_configuration_change_logs(script_id, changed_at DESC);
CREATE INDEX IF NOT EXISTS idx_script_config_change_logs_user_time ON script_configuration_change_logs(changed_by, changed_at DESC);

-- ============================================================
-- Test Suites (grouping of scripts)
-- ============================================================
CREATE TABLE IF NOT EXISTS test_suites (
    id SERIAL PRIMARY KEY,
    name VARCHAR(200) NOT NULL UNIQUE,
    description TEXT DEFAULT NULL,
    config_xml TEXT DEFAULT NULL,
    is_parallel BOOLEAN NOT NULL DEFAULT FALSE,
    thread_count INT NOT NULL DEFAULT 1,
    tags JSONB DEFAULT NULL,
    created_by INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

DROP TRIGGER IF EXISTS update_test_suites_updated_at ON test_suites;
CREATE TRIGGER update_test_suites_updated_at BEFORE UPDATE ON test_suites
    FOR EACH ROW EXECUTE FUNCTION update_updated_at_column();

-- ============================================================
-- Suite-Script mapping (many-to-many)
-- ============================================================
CREATE TABLE IF NOT EXISTS suite_scripts (
    id SERIAL PRIMARY KEY,
    suite_id INT NOT NULL REFERENCES test_suites(id) ON DELETE CASCADE,
    script_id INT NOT NULL REFERENCES scripts(id) ON DELETE CASCADE,
    execution_order INT NOT NULL DEFAULT 0,
    UNIQUE (suite_id, script_id)
);

-- ============================================================
-- Execution Runs
-- ============================================================
CREATE TABLE IF NOT EXISTS execution_runs (
    id SERIAL PRIMARY KEY,
    run_name VARCHAR(200) NOT NULL,
    run_type run_type NOT NULL DEFAULT 'single',
    suite_id INT DEFAULT NULL REFERENCES test_suites(id) ON DELETE SET NULL,
    status run_status NOT NULL DEFAULT 'queued',
    total_scripts INT NOT NULL DEFAULT 0,
    passed_count INT NOT NULL DEFAULT 0,
    failed_count INT NOT NULL DEFAULT 0,
    error_count INT NOT NULL DEFAULT 0,
    skipped_count INT NOT NULL DEFAULT 0,
    duration_ms BIGINT DEFAULT NULL,
    environment VARCHAR(50) DEFAULT 'local',
    config_xml TEXT DEFAULT NULL,
    run_metadata JSONB DEFAULT NULL,
    triggered_by INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    started_at TIMESTAMP DEFAULT NULL,
    completed_at TIMESTAMP DEFAULT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Who receives the result by email, and when. Empty for runs that use the server default.
ALTER TABLE execution_runs ADD COLUMN IF NOT EXISTS result_mail JSONB;

CREATE INDEX IF NOT EXISTS idx_execution_runs_suite_latest ON execution_runs(suite_id, id DESC);

CREATE INDEX IF NOT EXISTS idx_runs_status ON execution_runs(status);
CREATE INDEX IF NOT EXISTS idx_runs_triggered_by ON execution_runs(triggered_by);
CREATE INDEX IF NOT EXISTS idx_runs_created_at ON execution_runs(created_at);

-- ============================================================
-- Execution Results (per-script result in a run)
-- ============================================================
CREATE TABLE IF NOT EXISTS execution_results (
    id SERIAL PRIMARY KEY,
    run_id INT NOT NULL REFERENCES execution_runs(id) ON DELETE CASCADE,
    script_id INT NOT NULL REFERENCES scripts(id) ON DELETE CASCADE,
    status result_status NOT NULL DEFAULT 'queued',
    duration_ms BIGINT DEFAULT NULL,
    error_message TEXT DEFAULT NULL,
    stack_trace TEXT DEFAULT NULL,
    screenshot_path VARCHAR(500) DEFAULT NULL,
    log_output TEXT DEFAULT NULL,
    started_at TIMESTAMP DEFAULT NULL,
    completed_at TIMESTAMP DEFAULT NULL
);

CREATE INDEX IF NOT EXISTS idx_results_run_id ON execution_results(run_id);
CREATE INDEX IF NOT EXISTS idx_results_script_status ON execution_results(script_id, status);

ALTER TABLE execution_results ADD COLUMN IF NOT EXISTS blocked_by_script_id INT REFERENCES scripts(id) ON DELETE SET NULL;
ALTER TABLE execution_results ADD COLUMN IF NOT EXISTS failure_details JSONB;
ALTER TABLE execution_results ADD COLUMN IF NOT EXISTS yaml_hash TEXT;

-- ============================================================
-- Execution Logs (real-time log streaming)
-- ============================================================
CREATE TABLE IF NOT EXISTS execution_logs (
    id BIGSERIAL PRIMARY KEY,
    run_id INT NOT NULL REFERENCES execution_runs(id) ON DELETE CASCADE,
    result_id INT DEFAULT NULL REFERENCES execution_results(id) ON DELETE CASCADE,
    log_level log_level NOT NULL DEFAULT 'INFO',
    message TEXT NOT NULL,
    detailed_description TEXT DEFAULT NULL,
    source_component VARCHAR(120) DEFAULT NULL,
    log_context JSONB DEFAULT NULL,
    timestamp TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_logs_run_timestamp ON execution_logs(run_id, timestamp);

-- ============================================================
-- Execution Artifacts (HTML/PDF reports)
-- ============================================================
CREATE TABLE IF NOT EXISTS execution_artifacts (
    id SERIAL PRIMARY KEY,
    run_id INT NOT NULL REFERENCES execution_runs(id) ON DELETE CASCADE,
    script_id INT DEFAULT NULL REFERENCES scripts(id) ON DELETE SET NULL,
    artifact_type VARCHAR(20) NOT NULL,
    file_name VARCHAR(500) NOT NULL,
    stored_path VARCHAR(1000) NOT NULL,
    file_size_bytes BIGINT DEFAULT NULL,
    mime_type VARCHAR(100) DEFAULT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_artifacts_run_id ON execution_artifacts(run_id);
CREATE INDEX IF NOT EXISTS idx_artifacts_type ON execution_artifacts(artifact_type);

-- The report files themselves. They are kept apart from execution_artifacts so that listing reports never reads them.
CREATE TABLE IF NOT EXISTS execution_artifact_contents (
    artifact_id INT PRIMARY KEY REFERENCES execution_artifacts(id) ON DELETE CASCADE,
    content BYTEA NOT NULL,
    sha256 CHAR(64) NOT NULL,
    stored_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- ============================================================
-- Centralized Application Logs (API + System + Audit)
-- ============================================================
CREATE TABLE IF NOT EXISTS app_logs (
    id BIGSERIAL PRIMARY KEY,
    timestamp TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP,
    action VARCHAR(120) NOT NULL,
    module VARCHAR(120) NOT NULL,
    severity VARCHAR(10) NOT NULL DEFAULT 'INFO',
    status VARCHAR(40) NOT NULL DEFAULT 'SUCCESS',
    user_id INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    username VARCHAR(120) DEFAULT NULL,
    message TEXT NOT NULL,
    request_id VARCHAR(120) DEFAULT NULL,
    http_method VARCHAR(10) DEFAULT NULL,
    http_path VARCHAR(600) DEFAULT NULL,
    http_status INT DEFAULT NULL,
    duration_ms INT DEFAULT NULL,
    metadata JSONB DEFAULT NULL
);

CREATE INDEX IF NOT EXISTS idx_app_logs_timestamp ON app_logs(timestamp DESC);
CREATE INDEX IF NOT EXISTS idx_app_logs_severity_timestamp ON app_logs(severity, timestamp DESC);
CREATE INDEX IF NOT EXISTS idx_app_logs_module_timestamp ON app_logs(module, timestamp DESC);
CREATE INDEX IF NOT EXISTS idx_app_logs_action_timestamp ON app_logs(action, timestamp DESC);
CREATE INDEX IF NOT EXISTS idx_app_logs_user_timestamp ON app_logs(user_id, timestamp DESC);
CREATE INDEX IF NOT EXISTS idx_app_logs_http_status_timestamp ON app_logs(http_status, timestamp DESC);

-- ============================================================
-- Scheduled Runs
-- ============================================================
CREATE TABLE IF NOT EXISTS scheduled_runs (
    id SERIAL PRIMARY KEY,
    name VARCHAR(200) NOT NULL,
    suite_id INT DEFAULT NULL REFERENCES test_suites(id) ON DELETE CASCADE,
    script_ids JSONB DEFAULT NULL,
    description TEXT DEFAULT NULL,
    cron_expression VARCHAR(100) NOT NULL,
    is_one_time BOOLEAN NOT NULL DEFAULT FALSE,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    environment VARCHAR(50) DEFAULT 'local',
    last_run_at TIMESTAMP DEFAULT NULL,
    next_run_at TIMESTAMP DEFAULT NULL,
    created_by INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT check_suite_or_scripts CHECK (suite_id IS NOT NULL OR script_ids IS NOT NULL)
);

-- Migration for existing tables (safe to re-run)
DO $$ BEGIN
    ALTER TABLE scheduled_runs ALTER COLUMN suite_id DROP NOT NULL;
EXCEPTION WHEN others THEN NULL;
END $$;
DO $$ BEGIN
    ALTER TABLE scheduled_runs ADD COLUMN script_ids JSONB DEFAULT NULL;
EXCEPTION WHEN duplicate_column THEN NULL;
END $$;
DO $$ BEGIN
    ALTER TABLE scheduled_runs ADD COLUMN description TEXT DEFAULT NULL;
EXCEPTION WHEN duplicate_column THEN NULL;
END $$;

-- ============================================================
-- Script Assignments (user <-> script, for tester role filtering)
-- ============================================================
CREATE TABLE IF NOT EXISTS script_assignments (
    id SERIAL PRIMARY KEY,
    user_id INT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    script_id INT NOT NULL REFERENCES scripts(id) ON DELETE CASCADE,
    assigned_by INT DEFAULT NULL REFERENCES users(id) ON DELETE SET NULL,
    assigned_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (user_id, script_id)
);

CREATE INDEX IF NOT EXISTS idx_script_assignments_user ON script_assignments(user_id);
CREATE INDEX IF NOT EXISTS idx_script_assignments_script ON script_assignments(script_id);
CREATE INDEX IF NOT EXISTS idx_script_assignments_assigned_by ON script_assignments(assigned_by);

-- ============================================================
-- Seed Data
-- ============================================================

-- An empty installation provisions its administrator from NOESIS_MASTER_PASSWORD at startup.

-- Script Categories
INSERT INTO script_categories (name, description, icon, color, sort_order) 
SELECT * FROM (VALUES
  ('Configuration', 'Configuration screen test scripts', 'pi-cog', '#6366f1', 1),
  ('Feature', 'Feature-based test scripts', 'pi-star', '#f59e0b', 2),
  ('Manual', 'Manual screen E2E test scripts', 'pi-file-edit', '#10b981', 3),
  ('Sanity', 'Sanity and smoke test scripts', 'pi-check-circle', '#ef4444', 4),
  ('API', 'API integration test scripts', 'pi-server', '#8b5cf6', 5),
  ('Dashboard', 'Dashboard and UI test scripts', 'pi-chart-bar', '#06b6d4', 6),
  ('Security', 'Access and security test scripts', 'pi-shield', '#f97316', 7),
  ('Intake', 'Intake and processing test scripts', 'pi-inbox', '#ec4899', 8)
) AS t(name, description, icon, color, sort_order)
WHERE NOT EXISTS (SELECT 1 FROM script_categories sc WHERE sc.name = t.name);

-- Register all discovered ST Scripts (inserted via init script)
-- (See backend/src/database/init.ts for seed data)

-- ============================================================
-- Gateway governance, operations, access, and audit
-- ============================================================
ALTER TABLE users ADD COLUMN IF NOT EXISTS mfa_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE users ADD COLUMN IF NOT EXISTS mfa_secret VARCHAR(64);

CREATE TABLE IF NOT EXISTS gateway_platforms (
  id VARCHAR(50) PRIMARY KEY, name VARCHAR(100) NOT NULL, description TEXT,
  status VARCHAR(20) NOT NULL DEFAULT 'operational', maintenance_message TEXT,
  expected_restore_at TIMESTAMP, updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS gateway_preferences (
  user_id INT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  favorites TEXT[] NOT NULL DEFAULT '{}', active_environment VARCHAR(30) NOT NULL DEFAULT 'uat',
  recent_platform VARCHAR(50), updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS platform_entitlements (
  id SERIAL PRIMARY KEY, user_id INT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  platform_id VARCHAR(50) NOT NULL, platform_role VARCHAR(30) NOT NULL DEFAULT 'viewer',
  environments TEXT[] NOT NULL DEFAULT ARRAY['development','uat'], expires_at TIMESTAMP,
  granted_by INT REFERENCES users(id) ON DELETE SET NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  UNIQUE(user_id,platform_id)
);
CREATE TABLE IF NOT EXISTS gateway_access_requests (
  id SERIAL PRIMARY KEY, user_id INT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  platform_id VARCHAR(50) NOT NULL, requested_role VARCHAR(30) NOT NULL DEFAULT 'viewer',
  environments TEXT[] NOT NULL DEFAULT ARRAY['uat'], justification TEXT NOT NULL,
  temporary_until TIMESTAMP, status VARCHAR(20) NOT NULL DEFAULT 'pending',
  reviewed_by INT REFERENCES users(id) ON DELETE SET NULL, review_note TEXT,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, reviewed_at TIMESTAMP
);
CREATE TABLE IF NOT EXISTS gateway_announcements (
  id SERIAL PRIMARY KEY, title VARCHAR(200) NOT NULL, message TEXT NOT NULL,
  severity VARCHAR(20) NOT NULL DEFAULT 'info', platform_id VARCHAR(50), role_target VARCHAR(30),
  starts_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, ends_at TIMESTAMP, is_active BOOLEAN DEFAULT TRUE,
  created_by INT REFERENCES users(id) ON DELETE SET NULL, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS gateway_audit (
  id BIGSERIAL PRIMARY KEY, user_id INT REFERENCES users(id) ON DELETE SET NULL,
  action VARCHAR(100) NOT NULL, platform_id VARCHAR(50), environment VARCHAR(30),
  details JSONB DEFAULT '{}'::jsonb, created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS gateway_access_templates (
  id SERIAL PRIMARY KEY, name VARCHAR(100) UNIQUE NOT NULL, description TEXT,
  entitlements JSONB NOT NULL DEFAULT '[]'::jsonb, created_by INT REFERENCES users(id) ON DELETE SET NULL,
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
