GRANT SELECT, INSERT ON broker_import_run_identity TO portfolio_runtime;
GRANT SELECT, INSERT, UPDATE ON broker_import_authority TO portfolio_runtime;
GRANT SELECT, INSERT ON broker_import_inbox, broker_import_page, broker_import_conflict, broker_import_application TO portfolio_runtime;
GRANT SELECT, INSERT ON broker_import_run TO portfolio_runtime;
GRANT UPDATE (terminal_payload,status,reason) ON broker_import_run TO portfolio_runtime;
GRANT USAGE ON SEQUENCE broker_import_ack_sequence TO portfolio_runtime;
