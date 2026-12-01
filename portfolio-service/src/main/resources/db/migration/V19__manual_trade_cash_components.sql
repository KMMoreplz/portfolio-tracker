CREATE FUNCTION ledger_check_trade_cash_component()
RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    is_fee boolean := TG_TABLE_NAME = 'ledger_fee';
    journal_id uuid;
    parent_kind text;
    trade_kind text;
    trade_cash numeric;
    trade_currency text;
    trade_cash_date date;
    other_included_amount numeric;
    compatible boolean := false;
BEGIN
    EXECUTE pg_catalog.format('SELECT o.ledger_id, o.kind,
        CASE WHEN o.kind = ''BOND_EVENT'' THEN b.event_kind ELSE o.kind END,
        c.amount, c.currency, c.cash_date
        FROM %1$I.ledger_operation o LEFT JOIN %1$I.ledger_bond_event b ON b.operation_id = o.id
        LEFT JOIN %1$I.ledger_cash_movement c ON c.operation_id = o.id
        WHERE o.id = $1', TG_TABLE_SCHEMA)
        INTO journal_id, parent_kind, trade_kind, trade_cash, trade_currency, trade_cash_date
        USING NEW.operation_id;

    IF is_fee AND parent_kind = 'FX_EXCHANGE' THEN
        -- V15 validates fees against the appropriate FX leg, not a ledger_cash_movement.
        RETURN NEW;
    END IF;

    IF (trade_kind = 'BUY' AND trade_cash < 0) OR (trade_kind = 'SELL' AND trade_cash > 0) THEN
        IF is_fee THEN
            compatible := NEW.treatment = 'SEPARATE' OR (NEW.currency = trade_currency
                AND NEW.cash_date = trade_cash_date AND (trade_kind = 'SELL' OR abs(NEW.amount) <= abs(trade_cash)));
        ELSE
            compatible := parent_kind = 'BOND_EVENT' AND sign(NEW.amount) = sign(trade_cash)
                AND (NEW.treatment = 'SEPARATE' OR NEW.currency = trade_currency);
        END IF;

        IF compatible AND parent_kind = 'BOND_EVENT' AND NEW.treatment = 'INCLUDED_IN_CASH' THEN
            IF trade_kind = 'BUY' THEN
                -- Both included components reduce the remaining debit. Touch the same guard from either trigger:
                -- concurrent inserts must see the earlier component or fail serialization, even at REPEATABLE READ.
                EXECUTE pg_catalog.format('INSERT INTO %1$I.ledger_trade_write_guard (ledger_id) VALUES ($1)
                    ON CONFLICT (ledger_id) DO UPDATE SET write_marker = NOT ledger_trade_write_guard.write_marker',
                    TG_TABLE_SCHEMA) USING journal_id;
            END IF;

            IF is_fee AND trade_kind = 'BUY' THEN
                EXECUTE pg_catalog.format('SELECT abs(amount) FROM %I.ledger_bond_accrued_interest
                    WHERE operation_id = $1 AND treatment = ''INCLUDED_IN_CASH''', TG_TABLE_SCHEMA)
                    INTO other_included_amount USING NEW.operation_id;
                compatible := abs(NEW.amount) + coalesce(other_included_amount, 0) <= abs(trade_cash);
            ELSIF NOT is_fee THEN
                -- A fee that reduces the reported sale credit must be recorded before its included interest.
                -- Interest retains its own analytical date; only the included fee must match the cash date.
                EXECUTE pg_catalog.format('SELECT abs(amount) FROM %I.ledger_fee
                    WHERE operation_id = $1 AND treatment = ''INCLUDED_IN_CASH'' AND currency = $2 AND cash_date = $3',
                    TG_TABLE_SCHEMA) INTO other_included_amount USING NEW.operation_id, trade_currency, trade_cash_date;
                compatible := abs(NEW.amount) <= CASE WHEN trade_kind = 'BUY'
                    THEN abs(trade_cash) - coalesce(other_included_amount, 0)
                    ELSE trade_cash + coalesce(other_included_amount, 0) END;
            END IF;
        END IF;
    END IF;

    IF compatible IS DISTINCT FROM true THEN
        IF is_fee THEN
            RAISE EXCEPTION 'Trade fee requires a matching trade and compatible cash components'
                USING ERRCODE = '23514', CONSTRAINT = 'ledger_fee_matches_trade_cash';
        END IF;
        RAISE EXCEPTION 'Accrued interest contradicts the recorded bond trade'
            USING ERRCODE = '23514', CONSTRAINT = 'ledger_bond_accrued_interest_trade';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER ledger_fee_matches_trade_cash BEFORE INSERT ON ledger_fee
    FOR EACH ROW EXECUTE FUNCTION ledger_check_trade_cash_component();

DROP TRIGGER ledger_bond_accrued_interest_trade ON ledger_bond_accrued_interest;
DROP FUNCTION ledger_check_bond_accrued_interest();
CREATE TRIGGER ledger_bond_accrued_interest_trade BEFORE INSERT ON ledger_bond_accrued_interest
    FOR EACH ROW EXECUTE FUNCTION ledger_check_trade_cash_component();
