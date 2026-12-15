-- Probe results are version-specific, invalidated atomically on draft edit.
ALTER TABLE iris_config_version ADD COLUMN capability_report_json LONGTEXT;
