-- Additive extension of android_test_history schema 1. Existing QA writers
-- keep their own user_version=1. No change to existing runs or measurements.
CREATE TABLE IF NOT EXISTS profile_scenarios (
    name TEXT NOT NULL, version INTEGER NOT NULL CHECK(version > 0),
    definition TEXT NOT NULL, sha256 TEXT NOT NULL,
    PRIMARY KEY(name, version)
);
CREATE TABLE IF NOT EXISTS profile_sessions (
    run_id INTEGER PRIMARY KEY REFERENCES runs(id),
    session_id TEXT NOT NULL UNIQUE, experiment TEXT NOT NULL, arm TEXT NOT NULL,
    scenario TEXT NOT NULL, scenario_version INTEGER NOT NULL,
    reference_commit TEXT, apk_commit TEXT, android_version TEXT,
    model TEXT, reasoning TEXT, skill TEXT, skill_revision TEXT,
    conditions_json TEXT NOT NULL, findings_json TEXT NOT NULL,
    FOREIGN KEY(scenario, scenario_version) REFERENCES profile_scenarios(name, version)
);
CREATE TABLE IF NOT EXISTS profile_evidence (
    run_id INTEGER NOT NULL REFERENCES profile_sessions(run_id),
    path TEXT NOT NULL, sha256 TEXT NOT NULL, bytes INTEGER NOT NULL CHECK(bytes >= 0),
    PRIMARY KEY(run_id, path)
);
CREATE TABLE IF NOT EXISTS profile_samples (
    run_id INTEGER NOT NULL REFERENCES profile_sessions(run_id),
    ordinal INTEGER NOT NULL, phase TEXT NOT NULL, repetition INTEGER NOT NULL CHECK(repetition >= 0),
    metric TEXT NOT NULL, value REAL, unit TEXT NOT NULL, tool TEXT NOT NULL,
    evidence TEXT, note TEXT,
    PRIMARY KEY(run_id, ordinal),
    CHECK(value IS NULL OR evidence IS NOT NULL),
    FOREIGN KEY(run_id, evidence) REFERENCES profile_evidence(run_id, path)
);
