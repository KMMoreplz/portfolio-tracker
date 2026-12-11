REVOKE ALL ON FUNCTION ledger_invalidate_valuation_cache(uuid, date, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION ledger_op_lookup_invalidate(uuid, date, text) FROM PUBLIC;

ALTER FUNCTION ledger_invalidate_valuation_cache(uuid, date, text) SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_op_lookup_invalidate(uuid, date, text) SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_cash_date() SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_trade_date() SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_bond_event() SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_fx_exchange() SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_effect_time() SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_op_all() SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_opening() SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_adjustment() SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_adjustment_cancel() SECURITY DEFINER SET search_path = pg_catalog;
ALTER FUNCTION ledger_trg_inv_ledger_all() SECURITY DEFINER SET search_path = pg_catalog;
